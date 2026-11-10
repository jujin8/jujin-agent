/**
 * 与框架无关的**循环原语** —— 不含会话、队列、审批记录与线程管理。
 *
 * <h2>这个模块的边界（写死，别靠记忆）</h2>
 * <ul>
 *   <li><b>属于这里</b>：{@code AgentLoop}（一轮内的模型↔工具循环）、{@code RunSink}
 *       （一轮内恰好一个 finished）、上下文压缩（{@code ContextPolicy}/{@code ContextCompressor}/
 *       {@code KeyFacts}/{@code ContextDigest}）、工具契约（{@code Tool}/{@code ToolRegistry}/
 *       {@code ToolSpec}/{@code ToolPolicy}）、模型端口（{@code AgentModel}）、
 *       事件协议（{@code EventProtocol}/{@code SessionEventType}）、审批判定（{@code ApprovalPolicy}）</li>
 *   <li><b>不属于这里</b>：会话级的东西 —— 受理/排队/心跳/挂起/取消/SSE 广播，那些在
 *       {@code jujin-agent-harness}。曾有人问"为什么不合并成一个 agent 运行时模块"：
 *       因为 {@code data} 依赖本模块（会话事件流要写盘），而 {@code data} **绝不能**
 *       看见 {@code TurnRunner}/{@code SessionHub}/线程池 —— 合并会把最底层和最高外壳焊死</li>
 * </ul>
 *
 * <p>本模块**零内部依赖**（只依赖 freeway-commons 与 slf4j）。加任何内部依赖之前先问：
 * 这条边会不会让 {@code data} 也能间接拿到上层的类？
 */
package com.jujin.agent.runtime;
