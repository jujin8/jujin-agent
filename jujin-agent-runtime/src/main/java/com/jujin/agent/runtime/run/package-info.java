/**
 * **长任务原语** —— 一个 run 从提交到终态的完整形状。
 *
 * <h2>为什么它属于 runtime，而不是领域</h2>
 * "一轮对话有边界"是循环的约束（{@link com.jujin.agent.runtime.loop.AgentLoop}），
 * 而"工作超过一轮"必须另有形态 —— 这就是 run。它不认识诊断、不认识采集、不认识回测：
 * {@code kind} 是调用方起的名字。runtime 一旦认识领域，"与框架无关"就不成立了。
 *
 * <h2>为什么七态</h2>
 * 见 {@link com.jujin.agent.runtime.run.RunStatus}：每一对"看起来一样"的结局，
 * 对使用者与排查者都不同 —— 在排队 vs 在跑、自己停的 vs 环境弄死的、没启动 vs 启动后挂了。
 *
 * <h2>与 steer 三态是同一条原理</h2>
 * cindy 的一次插话有三个结局：做成了（{@code steered}）/ 没做成但**还在队里、带原因**
 * （{@code queued(reason)}）/ 已经不在了（{@code gone}）。本项目 `RejectReason` 移植了其中的
 * "带原因"，但还没有"还在队里"这一态。
 *
 * <p>run 的七态是它在**另一个对象**上的应用：{@code QUEUED} 对应"还在队里"，
 * {@code SUCCEEDED/FAILED} 对应"做成了（成了/没成）"，而 {@code CANCELLED/INTERRUPTED/SKIPPED}
 * 是三种**不同性质的"没做成"**，各自带原因。判据只有一条：
 * **不要把两件不同的事说成同一件** —— 这个项目已经在它上面栽过两次
 * （诊断失败说成"暂无风险"、守卫静默通过）。
 *
 * <h2>本包不含什么</h2>
 * 不含执行、不含线程、不含持久化：执行由调用方（领域）负责，持久化由 `storage` 实现
 * {@link com.jujin.agent.runtime.run.RunStore}。这里只有形状。
 */
package com.jujin.agent.runtime.run;
