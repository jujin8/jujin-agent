package com.jujin.agent.assess.core;

import com.jujin.freeway.flow.TaskHandler;

import java.util.Map;

/**
 * DAG 任务的**供给契约** —— 图只写 {@code @name}，名字到实现由提供者给出。
 *
 * <h2>为什么要有这一层</h2>
 * 收口前装配器的构造器逐个注入 20 个具体节点类，`plannedHandlers()` 里再手写 20 行
 * {@code m.put(...)} —— 于是"加一个节点"必须改装配器，"加一个分析师"要同时改装配器与
 * 接线。那不是模块划分问题，是**图认识节点**：`flow` 想保持只认名字，就必须有人把
 * "名字 → 实现"从外面递进来。
 *
 * <p>现在：提供者（{@code node.NodeTasks} 这类）声明自己有哪些任务，装配器只做
 * 合并、查重、与 JSON 交叉校验，`flow` 一行节点代码都不认识。
 *
 * <h2>两条约束</h2>
 * <ul>
 *   <li><b>名字全局唯一</b>：两个提供者给出同名任务 = 接线错误，装配期直接抛，
 *       不做静默覆盖（覆盖会让"到底跑的是哪个"变成运气）；</li>
 *   <li><b>无状态、可重复调用</b>：{@link #tasks()} 在装配期被调用一次，
 *       但实现不该依赖"只被调一次"这个假设。</li>
 * </ul>
 */
public interface TaskProvider {

    /** 任务名（{@code core:plan}、{@code analyst:technical} 这类）→ 执行体。 */
    Map<String, TaskHandler> tasks();
}
