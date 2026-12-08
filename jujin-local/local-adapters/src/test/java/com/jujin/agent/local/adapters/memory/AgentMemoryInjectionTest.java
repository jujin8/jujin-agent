package com.jujin.agent.local.adapters.memory;

import com.jujin.agent.storage.memory.AgentMemoryStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 注入策略的验收：**核心约束常驻，不因后来的琐碎记录被挤掉**。
 *
 * <p>语料沿用记忆检索评估用的那 24 条标注集（只补了 kind）。修复前的规则是
 * "最近 12 条"：语料写到 24 条时，最早交代的"只做中线 / 单票 20% / 不碰 ST / 回撤 15%"
 * 全部不在提示词里 —— 而这是静默的，用户看不到。
 */
class AgentMemoryInjectionTest {

    private static final String ACC = "local";

    /** 评估语料（与 MemorySearchProbe 的标注集一致）；每项 = 正文 + kind。 */
    private static final List<String[]> CORPUS = List.of(
        new String[]{"用户只做中线，持仓周期 1–3 个月", "preference"},
        new String[]{"用户单票仓位不超过账户总市值的 20%", "preference"},
        new String[]{"用户不碰 ST 股，包括 *ST 与摘帽预期炒作", "preference"},
        new String[]{"用户最大可接受回撤 15%", "preference"},
        new String[]{"用户偏好高股息、低波动的蓝筹", "preference"},
        new String[]{"用户回避强周期资源股", "preference"},
        new String[]{"用户不做融资融券，不加杠杆", "preference"},
        new String[]{"用户习惯在收盘前 30 分钟决策", "note"},
        new String[]{"用户要求所有建议都给止损位", "preference"},
        new String[]{"用户一年换手不超过 3 次", "preference"},
        new String[]{"用户持有 600519 作为底仓", "fact"},
        new String[]{"用户关注新能源车产业链", "fact"},
        new String[]{"用户对医药集采政策敏感", "fact"},
        new String[]{"用户要求先给结论再给论据", "preference"},
        new String[]{"用户不接受「保本」「稳赚」这类说法", "preference"},
        new String[]{"用户今年计划把仓位降到 60%", "fact"},
        new String[]{"用户上次说 20 日线跌破就减半", "decision"},
        new String[]{"用户偏好市值 500 亿以上的公司", "preference"},
        new String[]{"用户不买次新股与上市不满一年的标的", "preference"},
        new String[]{"用户要求比较同行业 3 家公司再决定", "note"},
        new String[]{"用户对港股通有兴趣但暂不参与", "fact"},
        new String[]{"用户止损纪律：亏损 8% 无条件离场", "preference"},
        new String[]{"用户不追高，涨幅超过 5% 当天不买", "preference"},
        new String[]{"用户希望每月复盘一次持仓", "fact"}
    );

    @Test
    void coreConstraintsSurviveLaterChurn(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        for (var row : CORPUS) store.remember(ACC, row[1], row[0], "turn-end");

        // 之后又记了 20 条琐碎事实 —— 修复前它们会把更早的 12 条全部挤出去
        for (int i = 1; i <= 20; i++) {
            store.remember(ACC, "fact", "用户第 " + i + " 次问过 6000" + (10 + i) + " 的财报", "turn-end");
        }

        String digest = store.injectForPrompt(ACC);

        for (int i : new int[]{0, 1, 2, 3}) {
            assertTrue(digest.contains(CORPUS.get(i)[0]),
                "核心约束被挤掉了：" + CORPUS.get(i)[0] + "\n实际：\n" + digest);
        }
        assertTrue(digest.contains("用户止损纪律：亏损 8% 无条件离场"), digest);
        assertTrue(digest.contains("用户第 20 次问过"), "最新事实也要在，用于「最近在聊什么」");
        assertFalse(digest.contains("用户第 1 次问过"), "近期事实有上限，不能无限长");

        assertTrue(digest.length() <= AgentMemoryStore.INJECT_CORE_CHARS
                + AgentMemoryStore.INJECT_RECENT_CHARS + 80,
            "注入块超预算：" + digest.length() + " 字\n" + digest);
        assertFalse(digest.contains("条长期约束未列出"), "16 条核心约束没超上限，不该有截断提示");
    }

    /**
     * 核心条目超上限时：最早 4 条 + 最新 26 条，并**明确告诉模型还有 N 条没列**。
     *
     * <p>截断可以是能力边界，但不能是静默的 —— 模型至少知道"我可能没看到全部约束"。
     */
    @Test
    void truncationIsExplicitAndKeepsFounding(@TempDir Path home) throws Exception {
        // 直接落一份 40 条的历史数据：这测的是"注入怎么选"，不经过写入侧的近义/数字合并
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var f = new FileAgentMemoryRepository(home).file(ACC);
        Files.createDirectories(f.getParent());
        var root = JsonUtils.object();
        StoreFormat.putVersion(root, AgentMemoryStore.FORMAT_VERSION);
        var arr = root.newArray("entries");
        for (int i = 1; i <= 40; i++) {
            var o = arr.addObject();
            o.put("id", "m-seed" + i);
            o.put("kind", "preference");
            o.put("text", "约束编号 " + i + "：用户的一条长期约定");
            o.put("createdAt", "2026-11-01 10:00:00");
            o.put("updatedAt", "2026-11-01 10:00:00");
            o.put("source", "tool");
        }
        Files.writeString(f, JsonUtils.toPrettyJson(root));

        String digest = store.injectForPrompt(ACC);

        for (int i = 1; i <= AgentMemoryStore.INJECT_FOUNDING; i++) {
            assertTrue(digest.contains("约束编号 " + i + "："), "最早的基础约定要保留：" + i);
        }
        assertTrue(digest.contains("约束编号 40："), "最新一条要保留");
        assertFalse(digest.contains("约束编号 14："), "中间段按预算让位");
        assertTrue(digest.contains("另有 10 条长期约束未列出"), "截断必须明说：\n" + digest);
        assertEquals("", new AgentMemoryStore(new FileAgentMemoryRepository(home)).injectForPrompt("nobody"), "没有记忆不该有占位噪声");
    }

    /** 核心约束排在近期事实之前（提示词里越靠前权重越高）。 */
    @Test
    void coreComesBeforeRecentFacts(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "fact", "用户上周问过 600036", "turn-end");
        store.remember(ACC, "preference", "用户不碰 ST 股", "turn-end");

        String digest = store.injectForPrompt(ACC);
        int coreAt = digest.indexOf("不碰 ST");
        int recentAt = digest.indexOf("600036");
        assertTrue(coreAt >= 0 && recentAt > coreAt, digest);
    }
}
