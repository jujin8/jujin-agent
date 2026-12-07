/**
 * 诊断子系统 —— 一次诊断从"要查什么"到"结论 + 置信度 + 可回填的记录"的全过程。
 *
 * <table>
 *   <tr><th>包</th><th>装什么</th></tr>
 *   <tr><td>{@code assess.core}</td><td>契约与值类型 + 可复用纯逻辑（{@code KEY}、{@code DagNode}、
 *       {@code DiagnosisResult}、{@code RoleCatalog}、{@code InvestStyle}、{@code MemoryCaliber}）</td></tr>
 *   <tr><td>{@code assess.flow}</td><td><b>图机</b>：只认名字，不认识节点（{@code TaskGraphDriver}、
 *       {@code GraphSource}、{@code NodeAttributionInterceptor}）</td></tr>
 *   <tr><td>{@code assess.assembly}</td><td><b>装配</b>：把名字与实现对上（{@code PipelineAssembly}）
 *       与编排（{@code AnalyseGraph}）—— 唯一允许"认识全部节点"的地方</td></tr>
 *   <tr><td>{@code assess.node}</td><td>单个图节点（{@code PlanMaker}、{@code PmDecider}、
 *       {@code TradePlanner}、{@code DataAssembler}、{@code ResultAssembler}…）</td></tr>
 *   <tr><td>{@code assess.engine}</td><td>编排与重放（{@code DiagnosisEngine}、{@code DiagnosisReplayService}）</td></tr>
 *   <tr><td>{@code assess.analyst}</td><td>7 个分析角色及其提取器 —— **角色在这里**，不在根包</td></tr>
 *   <tr><td>{@code assess.debate}</td><td>多空辩论、风险辩论、观察员、摘要</td></tr>
 *   <tr><td>{@code assess.manager}</td><td>研究经理：调度各角色、追问、汇总</td></tr>
 *   <tr><td>{@code assess.contract}</td><td>节点间的输入/输出 record（纯数据，不含装配逻辑）</td></tr>
 *   <tr><td>{@code assess.render}</td><td>提示词**正文**与**装配**的唯一落点
 *       （{@code AnalystPrompts}/{@code DebatePrompts}/{@code ManagerPrompt}/{@code DiagnosisPrompts}、
 *       {@code SystemPrompts}、{@code ContextBlocks}）—— 只负责"怎么说"，不判断"要不要说"。
 *       节点包（analyst/debate/manager/node）里不得出现提示词正文或装配调用</td></tr>
 *   <tr><td>{@code assess.store}</td><td>诊断历史、记忆、检查点、节点缓存</td></tr>
 *   <tr><td>{@code assess.profile}</td><td>PM 档案：风格 + 判断史 + 校准效果</td></tr>
 * </table>
 *
 * <h2>三个词各管一件事（别再混着用）</h2>
 * <ul>
 *   <li><b>{@code assess}</b> —— **子系统**。模块名、根包、回答"这块代码是干什么的"。</li>
 *   <li><b>{@code analyst}</b> —— **角色**。7 个分析角色住在 {@code assess.analyst}。
 *       曾经系统与角色同名，角色被迫住进 {@code analyst.analyst}；2026-11-10 拆开。</li>
 *   <li><b>{@code diagnosis}</b> —— **一次诊断动作**。类名（{@code DiagnosisEngine}、
 *       {@code DiagnosisResult}、{@code DiagnosisMemory}）、磁盘目录
 *       {@code store/diagnosis/}、SSE 事件 {@code diagnosis_node}、工具名 {@code deep_diagnosis}、
 *       配置键 {@code diagnosis.*}、账本条目的 {@code source='diagnosis'}。</li>
 * </ul>
 *
 * <p><b>为什么不把 {@code Diagnosis*} 也改成 {@code Assess*}</b>：两个原因。
 * 一是会变成 {@code assess.engine.AssessEngine} —— 把刚在包层面拆掉的同名问题原样装回去；
 * 二是 {@code diagnosis} 主要长在**对外契约**上（工具名、事件名、磁盘目录、配置键、账本值），
 * 那是"产品换词"，不是包改名：要配磁盘迁移与配置兼容，漏一处就是静默失效。
 * 所以：子系统叫 assess，动作叫 diagnosis，角色叫 analyst。
 *
 * <h2>依赖方向</h2>
 * <p>{@code assembly → flow/node/engine → core}；{@code contract/render/store/debate/manager/profile}
 * 只向下依赖 core，彼此不互引（由 {@code scripts/check-cycles.sh} 在 {@code mvn verify} 时断言）。
 *
 * <p><b>{@code flow} 是不认识节点的</b>：它只处理"图里的 {@code @name} → 执行体"这件事，
 * 由 {@code check-packages.sh} ⑩ 断言 —— 一旦 {@code flow} 里出现对 {@code node/analyst/debate}
 * 的 import，图与节点之间就又没有边界了。
 *
 * <p><b>{@code assembly} 也不认识具体分析师</b>：分析师来自容器的 {@code List<Analyst>}，
 * 其余任务来自 {@code List<TaskProvider>}。加一个分析师只动接线，不动装配器。
 *
 * <p>LLM 客户端/传输/健康/用量/模型版本在独立模块 {@code engine-llm}（{@code com.jujin.agent.llm}），
 * 本模块只做投研编排、分析师、辩论、渲染与诊断存储。
 *
 * <p><b>纪律</b>：本模块不直连 {@code data.db}（一律走 {@code data.port}，
 * 由 {@code check-packages.sh} 阻断）；不依赖 {@code harness} / {@code web}。
 */
package com.jujin.agent.assess;
