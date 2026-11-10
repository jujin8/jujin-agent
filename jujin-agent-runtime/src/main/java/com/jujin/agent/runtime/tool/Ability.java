package com.jujin.agent.runtime.tool;

import java.util.List;

/**
 * 能力 —— **一个能力下有多个工具**。这是层级里的中间那一层。
 *
 * <p><b>为什么必须有这一层</b>（不是为了对称）：没有它，"回测"这种事无处安放。
 * 回测框架已经存在（`jujin-agent-quant` 的 78 个类 / 166 个测试），但它**从来不是
 * agent 能用的东西** —— 因为没有地方挂"这是一个能力"。
 * 挂上之后 agent 才真的会回测：能力 → 工具 → 引擎。
 *
 * <pre>
 *   Ability（回测能力）
 *     ├── Tool: list_strategies   看有哪些策略可用
 *     ├── Tool: run_backtest      跑一次回测
 *     └── Tool: compare_backtests 比较两次结果
 * </pre>
 *
 * <p><b>与 {@link Tool} 的判据</b>：
 * <ul>
 *   <li>{@link Ability} —— 一个**领域**的完整本事；有 id、有人读的名字、有边界</li>
 *   <li>{@link Tool} —— 能力对**模型**露出的一个具体动作；有参数 schema、有副作用等级</li>
 * </ul>
 *
 * <p><b>工具为什么按上下文生成（{@link #toolsFor}）而不是构造时固定</b>：
 * 工具闭包会捕获"当前账户/市场"（改自选只作用于该账户分区，诊断只跑该市场）。
 * 让 Ability 无状态、按请求生成工具，才能同时满足"单例复用"和"账户隔离"。
 */
public interface Ability {

    /** 稳定标识（日志/埋点/UI 分组用，改它等于改契约）。 */
    String id();

    /** 人读名字（"行情" / "回测" / "组合管理"）。 */
    String name();

    /** 这个能力整体能做什么（一句话，给编排与 UI 用）。 */
    String description();

    /**
     * 什么时候该动这个能力（可空）。
     *
     * <p>与工具级的 {@link Tool#whenToUse()} 分工：能力级回答"这类问题归我"，
     * 工具级回答"这个具体动作什么时候用"。
     */
    default String whenToUse() {
        return null;
    }

    /**
     * 在本上下文下可用的工具。
     *
     * @param ctx 账户与市场 —— 工具闭包据此限定作用域
     */
    List<Tool> toolsFor(AbilityContext ctx);

    /** 是否启用（可运行的开关；默认启用）。 */
    default boolean isEnabled() {
        return true;
    }
}
