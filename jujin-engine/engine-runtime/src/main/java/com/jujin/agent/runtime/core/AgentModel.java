package com.jujin.agent.runtime.core;

import java.util.List;

/**
 * 模型端口 —— 循环只依赖这一个接口。
 *
 * <p>为什么是端口而不是直接用 {@code LlmClient}：循环的正确性（工具调用对齐、错误回灌、
 * 轮数上限、停止条件）应该能**离线单测**，不需要网络也不需要真模型。
 * 领域模块实现本接口即可（{@code LlmClient} → {@code AgentModel} 的适配在 analyst 侧）。
 */
public interface AgentModel {

    /**
     * 模型声明的上下文窗口（token）。0 / 未实现 = 未知，调用方按保守值兜底。
     *
     * <p>为什么放在端口上而不是让上层去猜：应用现在只知道输出上限（max_tokens），
     * 模型 id 又是可配置的 —— 上下文压缩的预算必须从"这个模型到底能吃多少"推出来，
     * 而不是拍一个常数。
     */
    default long contextWindowTokens() {
        return 0;
    }


    /**
     * 包一层，把**token 级增量**转发给调用方；默认实现返回自身（= 不支持增量）。
     *
     * <p>为什么放在端口上：会话流要"边生成边显示"，但只有具体实现知道怎么开增量。
     * 以前是 `harness` 把 `model` 强转成 {@code assess.runtime.LlmAgentModel} 再开 ——
     * 于是外壳层认识了领域实现的类名，换个模型实现（测试替身、第二个供应商）
     * 增量就静默失效。端口上有这个方法之后，谁能开增量由实现自己决定。
     *
     * @param onDelta 每收到一段增量调用一次（实现按需合并/丢弃）
     */
    default AgentModel withDelta(java.util.function.Consumer<String> onDelta) {
        return this;
    }

    /**
     * 换一段**本轮的**系统提示；默认返回自身（= 不支持按轮换提示）。
     *
     * <p>为什么要这个：提示里含"今天几号、这个账户是谁、记得他什么"这类**每轮都不同**的
     * 内容，而 {@code TurnExecution} 是容器单例。没有这个入口，只能把日期/画像写死在
     * 启动时那一份提示里 —— 跑过午夜就错一天，切账户就串味。
     *
     * <p>段位与 {@link #withDelta} 相同：谁来拼消息由实现决定，循环只负责传形状。
     *
     * @param systemPrompt 本轮完整的系统提示（空串 = 不要系统消息）
     */
    default AgentModel withSystemPrompt(String systemPrompt) {
        return this;
    }

    /**
     * 包一层，把每次模型响应的 usage 转给调用方；默认返回自身（= 不上报）。
     *
     * <p>账单需要按轮聚合，由 TurnExecution 在创建 effectiveModel 时注册；
     * 具体模型实现决定一次响应是否包含续写/重试的累计 usage。
     */
    default AgentModel withUsage(java.util.function.Consumer<ModelUsage> onUsage) {
        return this;
    }

    /**
     * 基于完整历史与可用工具，给出下一步。
     *
     * @param history 到目前为止的完整对话（含工具结果）
     * @param tools   本回合可用的工具声明（顺序稳定，便于提示词缓存命中）
     * @return 模型的一次响应
     * @throws Exception 模型调用失败（循环会终止并报 {@link StopReason#MODEL_ERROR}，不吞）
     */
    AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) throws Exception;
}
