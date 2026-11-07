/**
 * 支撑层（support）—— 能力实现依赖的**领域服务**。
 *
 * <p><b>为什么它和 tools 在同一个 Maven 模块里</b>：这些服务（如组合状态的读写与估值）
 * 需要同时用到 {@code data}（存储）、{@code quant}（费用/回测口径）、{@code analyst}
 * （诊断结论）—— 也就是必须位于三者**之上**。而 data/quant/analyst 都不能依赖
 * analyst 之上的东西（否则成环）。所以它们的自然位置就是能力层这一层。
 *
 * <p><b>为什么不干脆叫 tools</b>：这两者职责不同，混在一个包会让人以为
 * "改这里就是在改 agent 的能力"。判据：
 * <ul>
 *   <li>{@code tools.*} —— 对**模型**暴露的工具（有 name/schema/invoke）</li>
 *   <li>{@code support.*} —— 对**内部**暴露的服务（被工具和 web 共用，模型看不到）</li>
 * </ul>
 *
 * <p><b>将来的拆分信号</b>：当 support 下的服务超过约 5 个、或它们之间形成自己的
 * 内聚子系统时，就该抽成独立模块（如 {@code jujin-agent-portfolio}）。
 * 现在只有一个（`PortfolioService`），为一个类开模块不划算。
 */
package com.jujin.agent.support;
