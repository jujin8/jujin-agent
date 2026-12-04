/**
 * 与框架无关的**循环原语** —— 不含会话、队列、审批记录与线程管理。
 *
 * <p>本模块**零内部依赖**（只依赖 freeway-commons 与 slf4j）。加任何内部依赖之前先问：
 * 这条边会不会让 {@code data} 也能间接拿到上层的类？
 *
 * <h2>五层（2026-11-10 从 32 类平铺拆开）</h2>
 *
 * <table>
 *   <tr><th>包</th><th>装什么</th></tr>
 *   <tr><td>{@link com.jujin.agent.runtime.core}</td><td>值类型与最小契约：
 *       {@code AgentReply}/{@code AgentMessage}/{@code AgentModel}（模型交互）、
 *       {@code ToolSpec}（工具的描述，模型看得见的那部分）、{@code StopReason}、
 *       {@code AgentEvent}、{@code CostTier}/{@code Sensitivity}（成本与敏感度）、
 *       {@code AgentBudget}、{@code SteerNote}</td></tr>
 *   <tr><td>{@link com.jujin.agent.runtime.tool}</td><td>工具协议：
 *       {@code Tool}/{@code ToolRegistry}/{@code ToolPolicy}、
 *       {@code Ability}/{@code AbilityContext}（能力池到工具的桥）、
 *       {@code ApprovalPolicy}、两个工具异常</td></tr>
 *   <tr><td>{@link com.jujin.agent.runtime.context}</td><td>上下文压缩：
 *       {@code ContextPolicy}/{@code ContextCompressor}/{@code ContextDigest}/
 *       {@code DigestSupport}/{@code KeyFacts}</td></tr>
 *   <tr><td>{@link com.jujin.agent.runtime.event}</td><td>事件协议与流解析：
 *       {@code RunSink}（一轮内恰好一个 finished）、{@code EventProtocol}/
 *       {@code EventGroup}/{@code SessionEventType}/{@code SessionEventNormalizer}、
 *       {@code LlmStreamParser}+{@code ToolCallAccumulator}</td></tr>
 *   <tr><td>{@link com.jujin.agent.runtime.loop}</td><td>装配与驱动：{@code AgentLoop}
 *       —— 一轮内的"模型 ↔ 工具"循环，唯一同时认识上面四层的地方</td></tr>
 * </table>
 *
 * <p>依赖方向固定：{@code loop → {tool, context, event} → core}，
 * 同层之间不互引（由 {@code scripts/check-cycles.sh} 在 {@code mvn verify} 时断言）。
 * 拆分的判据是**变更理由**：换事件协议不该动工具注册表，改压缩策略不该动循环。
 *
 * <h2>不属于这里的东西</h2>
 * <p>会话级的东西 —— 受理 / 排队 / 心跳 / 挂起 / 取消 / SSE 广播 —— 在 {@code jujin-agent-harness}。
 * 曾有人问"为什么不合并成一个 agent 运行时模块"：因为 {@code data} 依赖本模块（会话事件流要写盘），
 * 而 {@code data} **绝不能**看见 {@code TurnRunner}/{@code SessionHub}/线程池 ——
 * 合并会把最底层和最高外壳焊死。
 */
package com.jujin.agent.runtime;
