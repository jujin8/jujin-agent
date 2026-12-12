package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.event.EventGroup;
import com.jujin.agent.runtime.context.ContextDigest;

/**
 * 摘要的**契约**：提示词说什么、什么算失败、多长算超。
 *
 * <p>这块质量几乎全在提示词上，所以提示词里的每条要求都要能被断言 ——
 * 否则改一个字就悄悄改掉了行为。
 */
class ContextDigestTest {

    @Test
    void promptForbidsSilentDetailLoss() {
        var p = ContextDigest.SYSTEM_PROMPT;
        assertTrue(p.contains("数字"), "必须要求保留数字");
        assertTrue(p.contains("日期"));
        assertTrue(p.contains("标的代码"));
        assertTrue(p.contains("用户最初的需求原文"), "长会话里最容易被忘的就是这句");
        assertTrue(p.contains("结论"), "中间过程可丢，判断不能丢");
        assertTrue(p.contains("风险"), "风险提示必须留");
    }

    /** 旧摘要要作为输入给进去（滚动合并），不能每次重来。 */
    @Test
    void userPromptMergesThePreviousDigest() {
        var p = ContextDigest.userPrompt("旧摘要：用户问 600519",
            List.of("用户：帮我看看茅台", "助手：现价 1444.99 元"));
        assertTrue(p.contains("旧摘要：用户问 600519"), "旧摘要必须带上");
        assertTrue(p.contains("1444.99"), "被压掉的内容必须带上");
        assertTrue(p.contains("合并"), "提示要说明是合并而不是覆盖");
    }

    @Test
    void noPreviousDigestIsFine() {
        var p = ContextDigest.userPrompt(null, List.of("第一句"));
        assertFalse(p.contains("上一版摘要"));
        assertTrue(p.contains("第一句"));
    }

    /** 空 / "无显著进度" 都算失败 —— 不能把一句话当成摘要写进上下文。 */
    @Test
    void emptyOrNothingIsNotASummary() {
        assertNull(ContextDigest.parse(null));
        assertNull(ContextDigest.parse("   "));
        assertNull(ContextDigest.parse(ContextDigest.NOTHING));
        assertNull(ContextDigest.parse("(无显著进度)"));
    }

    @Test
    void emptyDigestUsesTheSameStructuredResponseAsARealSummary() {
        String empty = "{\"summary\":\"" + ContextDigest.NOTHING + "\"}";
        assertTrue(ContextDigest.SYSTEM_PROMPT.replaceAll("\\s+", "").contains(empty));
    }

    @Test
    void keepsRealSummary() {
        var s = ContextDigest.parse("用户问 600519；现价 1444.99 元（-0.55%）；结论：企稳");
        assertNotNull(s);
        assertTrue(s.contains("1444.99"));
    }

    /** 超长按句截断，而不是硬切半个字。 */
    @Test
    void overlongSummaryIsCutAtSentence() {
        var raw = "第一句结论。" + "填充内容".repeat(300);
        var s = ContextDigest.parse(raw);
        assertNotNull(s);
        assertTrue(s.length() <= ContextDigest.MAX_CHARS + 1, "长度 " + s.length());
        assertTrue(s.endsWith("…"));
    }

    /** 事件类型已登记（客户端/规整器据此识别）。 */
    @Test
    void digestEventTypeIsRegistered() {
        assertEquals("context_digest", SessionEventType.CONTEXT_DIGEST.type());
        assertEquals(EventGroup.STEP, EventGroup.of("context_digest"));
    }
}
