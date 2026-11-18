package com.jujin.agent.assess.core;

import com.jujin.agent.runtime.prompt.PromptMarkdown;

import java.util.Map;

/**
 * 输出纪律块 — 追加进每个要求 JSON 回复的提示词，全管线一处声明。
 *
 * <p>每条规则都对应一次实测故障，不是抽象偏好：
 * <ul>
 *   <li>禁英文双引号：辩论论据与盘前检查清单曾以未转义 {@code "} 引用观点，
 *       parseJsonSafely 两轮修复均失败（2026-09 三次 full 实测中的 {@code Expected ','}）；</li>
 *   <li>禁 markdown 围栏：{@code ```json} 包裹曾走 sanitize 兜底，浪费一轮修复；</li>
 *   <li>长度上限：flash 为混合推理模型，reasoning 吃满预算时 {@code finish=length}
 *       把正文截在 JSON 字符串中段（{@code Unterminated string}）；上限让产出通常
 *       远小于预算，溢出时截断点也更可能落在无关尾部。</li>
 * </ul>
 */
public final class PromptRules {

    private PromptRules() {}

    /** 所有 JSON 回复共用的输出纪律。 */
    public static final String JSON_OUT = PromptMarkdown.load(
        PromptRules.class, "prompts/output-rules.md");

    /** PM（DAG 与 agent 模式）共用的决策纪律。 */
    public static final String PM_DECISION_CORE = PromptMarkdown.load(
        PromptRules.class, "prompts/pm-decision-core.md");

    /** 普通分析师共用的 JSON 输出块；summaryRule 承载风格差异。 */
    public static final String ANALYST_JSON = analystJson("<2-3 sentence analysis in Chinese>");

    public static String analystJson(String summaryRule) {
        return PromptMarkdown.load(PromptRules.class, "prompts/analyst-json.md",
            Map.of("summaryRule", summaryRule == null || summaryRule.isBlank()
                ? "<2-3 sentence analysis in Chinese>" : summaryRule));
    }

    /** 追加每字段长度上限（单位：字符），拼在 {@link #JSON_OUT} 之后。 */
    public static String limits(String... fieldCaps) {
        return "\n        Length caps: " + String.join("; ", fieldCaps) + ".";
    }
}
