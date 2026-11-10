/**
 * 外壳层（harness）—— 决定 agent **怎么跑**，而不是**能做什么**。
 *
 * <p><b>判据</b>（判一个类属于这里还是 {@code jujin-agent-runtime}）：
 * <ul>
 *   <li>{@code tools}：能被模型用参数调用、返回数据，独立完成一件事 → 加到能力清单</li>
 *   <li>{@code harness}（本包）：决定谁批准、跑多久、出错怎么算、会话怎么存、
 *       事件怎么推、新旧路怎么对照 → 不加到能力清单</li>
 * </ul>
 *
 * <p><b>反例说明为什么需要这条线</b>：{@code ShadowRunner} 曾经住在 {@code tools} 里，
 * 但它从不出现在模型看到的工具清单中 —— 它做的是"同一句输入跑两条路并记录差异"。
 * 把它和 {@code get_quote} 放在同一个包，会让"能力清单"这个概念失真，
 * 也会让人误以为新增能力必须从一个叫 tools 的目录里找。
 *
 * <p><b>依赖方向</b>：{@code runtime ← harness ← app}。harness 可以调工具，
 * 工具不许知道 harness 存在（否则"这个工具能不能在 shadow 里调"会污染工具实现）。
 */
package com.jujin.agent.harness;
