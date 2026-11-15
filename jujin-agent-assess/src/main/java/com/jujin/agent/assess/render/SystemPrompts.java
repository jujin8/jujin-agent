package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;

import java.util.List;

/**
 * 提示词的**唯一装配点** —— 输出纪律块 + 角色正文 + 字段长度上限，全管线一处拼。
 *
 * <h2>为什么必须收成一处</h2>
 * 收口前实测：同一段输出纪律（{@link PromptRules#JSON_OUT}）在 9 个类里各拼一次，
 * 14 处系统提示词中<b>只有 {@code AnalystBase} 那 1 处把纪律块放在最前</b>，其余 13 处都是
 * {@code 正文 + JSON_OUT}。DeepSeek/GLM 用的是 exact-prefix 缓存，正文一开头就分叉，
 * 公共前缀长度 ≈ 0 —— 分析师节点当初只有 1–7% 命中率（后来单独修过），
 * debate / observer / manager / plan / trader / pm 一直没人修，仍在低位。
 *
 * <p>所以这里只有两条规矩，都由方法签名表达，不靠人记：
 * <ul>
 *   <li>{@link #system} —— 系统提示词。纪律块**放最前**，公共前缀 = 整块纪律；</li>
 *   <li>{@link #user} —— 单轮用户消息。正文（含本股的上下文）本来就不共享，
 *       把纪律块放前面只会挤在数据前面，所以**追加在末尾**。</li>
 * </ul>
 *
 * <p>构建期断言（{@code scripts/check-packages.sh} ⑨）要求 {@code assess/render} 之外
 * 不得出现 {@code PromptRules} —— 想加一段新提示词，只能从这里走。
 */
public final class SystemPrompts {

    private SystemPrompts() {}

    /**
     * 系统提示词：纪律块在**前**，正文与长度上限在**后**。
     *
     * <p>顺序不是审美问题：它决定了 6 个分析师 + 3 个辩论席能否共享缓存前缀。
     * 纪律块只有几十 tokens，放最前就是每个节点都能命中的公共段。
     */
    public static String system(String body, String... fieldCaps) {
        return PromptSections.assemble("", List.of(
            new PromptSection("rules", 0, PromptRules.JSON_OUT),
            new PromptSection("body", 10, nullToEmpty(body)),
            new PromptSection("caps", 20, caps(fieldCaps))));
    }

    /**
     * 单轮用户消息：正文在前，纪律块与长度上限追加在**后**。
     *
     * <p>用于"正文就是这只股票的上下文"的场景（定向追问、复盘反思）—— 每条消息本来
     * 就不一样，前缀共享无从谈起，纪律块跟在最后更贴近模型要输出的那一段。
     */
    public static String user(String body, String... fieldCaps) {
        return PromptSections.assemble("", List.of(
            new PromptSection("body", 0, nullToEmpty(body)),
            new PromptSection("rules", 10, PromptRules.JSON_OUT),
            new PromptSection("caps", 20, caps(fieldCaps))));
    }

    private static String caps(String... fieldCaps) {
        if (fieldCaps == null || fieldCaps.length == 0) return "";
        return PromptRules.limits(fieldCaps);
    }

    private static String nullToEmpty(String body) {
        return body == null ? "" : body;
    }
}
