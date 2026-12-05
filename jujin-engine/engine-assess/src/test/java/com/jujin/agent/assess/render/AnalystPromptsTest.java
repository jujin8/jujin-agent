package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.AnalystRole;
import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 七位分析师的岗位说明 —— 只测**形状**，不测措辞（措辞会变，形状不该变）。
 *
 * <p>这里的断言防的是两种真实会发生的错：新加一个角色却忘了在
 * {@link AnalystPrompts#forRole} 里登记（运行时才炸），以及某个角色的正文被改成空串
 * （系统提示词只剩输出纪律，模型仍然回答，只是答得很差 —— 这种错没人会收到报警）。
 */
class AnalystPromptsTest {

    private static final List<String> ROLES = List.of(
        AnalystRole.TECHNICAL, AnalystRole.FUNDAMENTALS, AnalystRole.SENTIMENT,
        AnalystRole.NEWS, AnalystRole.POLICY, AnalystRole.LOCKUP, AnalystRole.HOT_MONEY);

    @Test
    void everyRoleHasABody() {
        for (String role : ROLES) {
            for (Market m : Market.values()) {
                String body = AnalystPrompts.forRole(role, m, "value");
                assertFalse(body.isBlank(), role + "/" + m + " 的正文是空的");
                assertTrue(body.length() > 200, role + "/" + m + " 的正文只有 " + body.length() + " 字符，疑似被截断");
                assertTrue(body.contains("Output as JSON"), role + " 没有声明输出字段");
            }
        }
    }

    /** 未登记的角色必须响亮地失败，而不是悄悄给一段默认正文。 */
    @Test
    void unknownRoleFailsLoudly() {
        var e = assertThrows(IllegalStateException.class,
            () -> AnalystPrompts.forRole("analyst_not_registered", Market.CN, "value"));
        assertTrue(e.getMessage().contains("analyst_not_registered"), e.getMessage());
    }

    /** 流派只影响基本面那一段：其余角色换流派应逐字相同。 */
    @Test
    void onlyFundamentalsVariesByStyle() {
        for (String role : ROLES) {
            String value = AnalystPrompts.forRole(role, Market.CN, "value");
            String momentum = AnalystPrompts.forRole(role, Market.CN, "momentum");
            if (AnalystRole.FUNDAMENTALS.equals(role)) {
                assertNotEquals(value, momentum, "基本面应按流派换框架");
            } else {
                assertEquals(value, momentum, role + " 不该受流派影响");
            }
        }
    }

    /** 系统提示词 = 纪律块（公共前缀）+ 正文 + 统一上限。 */
    @Test
    void systemPromptKeepsTheSharedBlockFirst() {
        for (String role : ROLES) {
            String p = AnalystPrompts.systemFor(role, Market.CN, "value");
            assertTrue(p.startsWith(PromptRules.JSON_OUT), role + " 的纪律块不在最前");
            assertTrue(p.endsWith("Length caps: llm_summary <=200 chars."), role + " 缺少统一上限");
        }
    }

    /** 追问走用户消息：正文在前、纪律块在后（前缀共享无从谈起，别挤开数据）。 */
    @Test
    void followupKeepsTheBodyFirst() {
        String p = AnalystPrompts.followup("[报告正文]", "这家公司的现金流有问题吗？");
        assertTrue(p.startsWith("[报告正文]"));
        assertTrue(p.contains("这家公司的现金流有问题吗？"));
        assertTrue(p.endsWith("Length caps: llm_followup_answer <=300 chars."));
    }
}
