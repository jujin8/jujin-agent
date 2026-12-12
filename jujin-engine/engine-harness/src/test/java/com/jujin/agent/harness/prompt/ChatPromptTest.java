package com.jujin.agent.harness.prompt;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对话系统提示的**三件事**：前缀稳定、动态部分真的进去了、没有就明说。
 *
 * <p>前缀稳定不是洁癖：DeepSeek/GLM 用 exact-prefix 缓存，正文从第 0 个字符就分叉
 * 等于每一轮都按原价付费（分析师那边曾因此只有 1–7% 命中率）。
 */
class ChatPromptTest {

    @Test
    void staticCoreIsThePrefixForEveryContext() {
        var a = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "本地账户", "", ""));
        var b = ChatPrompt.build(new ChatContext(LocalDate.of(2027, 3, 1), "妈妈的账户",
            "风险承受 保守型", "- [偏好] 不碰 ST\n"));

        assertTrue(a.startsWith(ChatPrompt.CORE), "动态内容不能跑到静态正文前面");
        assertTrue(b.startsWith(ChatPrompt.CORE));

        // 两份提示的最长公共前缀至少是整段正文（= 缓存命中）
        int common = 0;
        int max = Math.min(a.length(), b.length());
        while (common < max && a.charAt(common) == b.charAt(common)) common++;
        assertTrue(common >= ChatPrompt.CORE.length(),
            "公共前缀只有 " + common + "，正文 " + ChatPrompt.CORE.length());
    }

    /** 同样的动态上下文产生同样提示；只有日期变化时，差异在动态尾部。 */
    @Test
    void identicalContextIsStableAndChangedContextOnlyChangesTail() {
        var a = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "本地账户", "", ""));
        var b = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "本地账户", "", ""));
        var c = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 12), "本地账户", "", ""));

        assertEquals(a, b, "没有变化时不应制造新的提醒内容");
        assertTrue(c.startsWith(ChatPrompt.CORE), "变化仍只能落在动态尾部");
        assertNotEquals(a, c);
        int common = 0;
        int max = Math.min(a.length(), c.length());
        while (common < max && a.charAt(common) == c.charAt(common)) common++;
        assertTrue(common >= ChatPrompt.CORE.length(), "静态正文前缀必须保持不变");
    }

    @Test
    void carriesTodayAndWeekday() {
        var p = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "", "", ""));
        assertTrue(p.contains("2026-11-11"), p);
        assertTrue(p.contains("周三"), p);
    }

    @Test
    void carriesProfileAndMemories() {
        var p = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "本地账户",
            "风险承受 稳健型；期限 中期；单笔上限 20 万元",
            "- [偏好] 不碰 ST 股\n- [决策] 20 日线跌破就走\n"));

        assertTrue(p.contains("本地账户"));
        assertTrue(p.contains("稳健型"));
        assertTrue(p.contains("不碰 ST 股"));
        assertTrue(p.contains("20 日线跌破就走"));
    }

    /** 没画像必须**明说未设置**，否则模型会自己假设一个用户，给出不合适的仓位。 */
    @Test
    void missingProfileIsSaidOutLoud() {
        var p = ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 11), "", "", ""));
        assertTrue(p.contains("未设置"), p);
    }

    @Test
    void toolLedgerIsAnOrderedDynamicSection() {
        var ctx = new ChatContext(LocalDate.of(2026, 11, 11), "本地账户", "", "");
        String ledger = "=== 历史工具调用台账 ===\n- evidenceId=E1 | tool=get_quote | status=OK | summary=现价";
        String p = ChatPrompt.build(ctx, ledger);
        assertTrue(p.startsWith(ChatPrompt.CORE), "工具台账也必须排在静态正文之后");
        assertTrue(p.contains("evidenceId=E1"));
        int context = p.indexOf("## 本轮上下文");
        int ledgerAt = p.indexOf("=== 历史工具调用台账 ===");
        assertTrue(context >= 0 && ledgerAt > context, "context 在前、工具台账在后");
    }

    @Test
    void evidenceCardsAreAppendedToDynamicSectionOnly() {
        var ctx = new ChatContext(LocalDate.of(2026, 11, 11), "本地账户", "", "");
        String evidence = "## 跨轮证据卡片\n"
            + "以下为本会话已取用的证据（外部/本地），编号跨轮有效。引用外部事实时在正文标注 [E#]；"
            + "不得改写或重新编号，没有引用就不要标。\n"
            + "- [E1] 公告一（example.com，2026-12-01）\n  https://example.com/e1\n  摘要一";
        String ledger = "=== 历史工具调用台账 ===\n- evidenceId=E1 | tool=web_search | status=OK";
        String p = ChatPrompt.build(ctx, ledger, evidence);

        assertTrue(p.startsWith(ChatPrompt.CORE), "证据卡片也必须排在静态正文之后");
        int context = p.indexOf("## 本轮上下文");
        int evidenceAt = p.indexOf("## 跨轮证据卡片");
        int ledgerAt = p.indexOf("=== 历史工具调用台账 ===");
        assertTrue(context >= 0 && evidenceAt > context && ledgerAt > evidenceAt,
            "动态区顺序：context → 证据卡片 → 工具台账");
        assertTrue(p.contains("[E1]"));

        // 旧两参重载行为不变：不注入证据块。
        String withoutEvidence = ChatPrompt.build(ctx, ledger);
        assertFalse(withoutEvidence.contains("## 跨轮证据卡片"));
    }

    @Test
    void emptyContextStillHasCore() {
        assertFalse(ChatPrompt.build(null).isBlank());
        assertFalse(ChatPrompt.build(ChatContext.empty()).isBlank());
        assertTrue(ChatPrompt.coreChars() > 500);
    }

    /** 周末要能提示"最新行情是上一交易日" —— 否则周六也会说"今天盘中"。 */
    @Test
    void weekendNoteOnlyOnWeekend() {
        assertEquals("", ChatPrompt.marketNote(LocalDate.of(2026, 11, 11)));   // 周三
        assertFalse(ChatPrompt.marketNote(LocalDate.of(2026, 11, 14)).isBlank()); // 周六
        assertTrue(ChatPrompt.build(new ChatContext(LocalDate.of(2026, 11, 14), "", "", ""))
            .contains("市场："), "周末状态必须进入本轮上下文");
    }

    /** 正文要有**角色定义**（没有角色，模型会退化成通用问答）。 */
    @Test
    void coreDefinesTheRole() {
        assertTrue(ChatPrompt.CORE.contains("你是聚金"), "缺角色定义");
        assertTrue(ChatPrompt.CORE.contains("A 股"), "缺市场范围");
    }

    @Test
    void coreKeepsTheRequiredSourcesForNumericClaims() {
        for (String tool : java.util.List.of("get_quotes", "get_price_history", "sector_trend",
                "get_valuation", "get_fundamentals", "get_profile")) {
            assertTrue(ChatPrompt.CORE.contains(tool), "取数指引缺少 " + tool);
        }
        assertTrue(ChatPrompt.CORE.contains("单季反推"));
        assertTrue(ChatPrompt.CORE.contains("通用决策阈值"));
    }
}
