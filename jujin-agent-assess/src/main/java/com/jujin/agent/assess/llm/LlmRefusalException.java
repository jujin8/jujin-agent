package com.jujin.agent.assess.llm;

/**
 * **模型拒答** —— 供应商的内容策略把这次请求挡下了，模型返回的是一句拒绝，不是 JSON。
 *
 * <h2>为什么要单独一个异常</h2>
 * 端到端实跑（2026-11-11）里，政策分析师每轮都以这句话返回：
 * <pre>"The request was rejected because it was considered high risk"</pre>
 * 它是 **HTTP 200**，所以既不是网络错误也不是 4xx/5xx —— 只能落进"内容不是 JSON"这条路径，
 * 于是日志写的是 `parseJsonSafely both attempts failed`，节点降级成"分析暂不可用"。
 * 后果有两个，都不小：
 * <ul>
 *   <li><b>诊断少了一个维度而没人知道</b>：降级文本被当成"模型偶尔抽风"，
 *       而不是"这家供应商不接受这类提示词"；</li>
 *   <li><b>白烧一次调用</b>：同一个提示词重试一次，得到同一句拒绝。</li>
 * </ul>
 * 把"拒答"从"格式坏了"里分出来之后：分析师的错误信息能说清原因（进 PM 提示词与界面），
 * 重试逻辑也不再对同一提示词重打一次。
 *
 * <p>注意：它<strong>不是</strong>实现错误 —— 它的 message 是供应商原话，
 * 不要吞掉；上层可以据此决定降级、换提示词或如实报告缺失。
 */
public class LlmRefusalException extends RuntimeException {

    public LlmRefusalException(String providerMessage) {
        super("模型拒答（供应商内容策略）：" + providerMessage);
    }
}
