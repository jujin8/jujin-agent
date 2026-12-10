package com.jujin.agent.analysis;

import com.jujin.agent.assess.engine.DiagnosisReplayService;
import com.jujin.agent.assess.engine.DiagnosisReplayPort;

import com.jujin.agent.assess.core.SearchRouter;

import com.jujin.agent.assess.assembly.PipelineAssembly;

import com.jujin.agent.assess.core.TaskProvider;

import com.jujin.agent.assess.flow.GraphSource;

import com.jujin.agent.assess.node.NodeTasks;

import com.jujin.agent.assess.node.ReflectionEngine;

import com.jujin.agent.assess.node.QualityGuard;

import com.jujin.agent.assess.node.DataAssembler;

import com.jujin.agent.assess.node.PmDecider;

import com.jujin.agent.assess.node.TradePlanner;

import com.jujin.agent.assess.node.PlanMaker;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.assembly.AnalyseGraph;

import com.jujin.agent.assess.node.CompletenessGate;

import com.jujin.agent.llm.LlmClientDefault;

import com.jujin.agent.llm.LlmClient;

import com.jujin.agent.assess.analyst.*;
import com.jujin.agent.assess.debate.*;
import com.jujin.agent.assess.manager.ResearchManager;
import com.jujin.freeway.ioc.Binder;

/**
 * 诊股管线组件 —— 七位分析师、多空/风险辩论、图与各节点、三档 LLM 客户端。
 *
 * <h2>分析师必须 bind + contribute 成对</h2>
 * {@code ResearchManager} 靠容器的 {@code List<Analyst>} 拿到可追问的分析师。
 * **只 bind 具体类不够** —— 那会让 list 为空，{@code ask_analyst} 变成
 * "未知分析师（可用：）"，而且不报错。与"能力池漏 contribute"是同一类错误。
 *
 * <p>LLM 域组件**恒注册**：blank-key 客户端可安全构造，HTTP 层由
 * {@code LlmGateFilter} 统一门控，这里不再按 ready 分叉（旧实现按就绪状态分叉，
 * 导致运行时补 key 要重启）。
 */
final class AnalystWiring {

    void bind(Binder b) {
        // Diagnosis pipeline sub-components (field-injected into AnalyseGraph)
        b.bind(AnalystMarket.class).to(AnalystMarket.class);
        b.bind(AnalystFundamentals.class).to(AnalystFundamentals.class);
        b.bind(AnalystSentiment.class).to(AnalystSentiment.class);
        b.bind(AnalystNews.class).to(AnalystNews.class);
        b.bind(AnalystPolicy.class).to(AnalystPolicy.class);
        b.bind(AnalystLockup.class).to(AnalystLockup.class);
        b.bind(AnalystHotMoney.class).to(AnalystHotMoney.class);
        b.contribute(Analyst.class).addDeferred(AnalystMarket.class);
        b.contribute(Analyst.class).addDeferred(AnalystFundamentals.class);
        b.contribute(Analyst.class).addDeferred(AnalystSentiment.class);
        b.contribute(Analyst.class).addDeferred(AnalystNews.class);
        b.contribute(Analyst.class).addDeferred(AnalystPolicy.class);
        b.contribute(Analyst.class).addDeferred(AnalystLockup.class);
        b.contribute(Analyst.class).addDeferred(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        // agent 模式的诊断入口（mode=agent）：PM 自己决定问哪个节点，DAG 原样保留
        b.bind(com.jujin.agent.assess.agent.AgentDiagnosis.class)
            .to(com.jujin.agent.assess.agent.AgentDiagnosis.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(DiagnosisEngine.class).to(AnalyseGraph.class);
        // 能力层只依赖端口：挡在具体图后面，工具契约才能离线验证
        b.bind(com.jujin.agent.assess.engine.DiagnosisPort.class)
            .to(c -> com.jujin.agent.assess.engine.DiagnosisPort.of(
                c.get(com.jujin.agent.assess.engine.DiagnosisEngine.class)));
        b.bind(PlanMaker.class).to(PlanMaker.class);
        b.bind(TradePlanner.class).to(TradePlanner.class);
        b.bind(PmDecider.class).to(PmDecider.class);
        b.bind(com.jujin.agent.assess.core.ConfidenceCalibrationService.class)
            .to(com.jujin.agent.assess.core.ConfidenceCalibrationService.class);
        b.bind(DataAssembler.class).to(DataAssembler.class);
        b.bind(QualityGuard.class).to(QualityGuard.class);
        b.bind(ReflectionEngine.class).to(ReflectionEngine.class);
        b.bind(PipelineAssembly.class).to(PipelineAssembly.class);
        // 图定义（数据）与任务供给（实现）分开注入：装配器只认接口，
        // 加节点 = 写一个 TaskProvider 并 contribute，装配器不用改。
        b.bind(GraphSource.class).to(GraphSource.class);
        b.bind(NodeTasks.class).to(NodeTasks.class);
        b.contribute(TaskProvider.class).addDeferred(NodeTasks.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // 异步重放编排只依赖端口（测试可替换），实现仍是同一个逐日重放服务。
        b.bind(DiagnosisReplayPort.class).to(DiagnosisReplayService.class);
        // LLM client bindings (fast / deep / thinking)
        // 具体客户端保留为 baseline（全局配置）；对外暴露 router：账户覆盖模型/网关时
        // 按 endpoint 复用 sibling client，无覆盖时完全走 baseline。
        b.bind(LlmClientDefault.FastLlmClient.class).to(LlmClientDefault.FastLlmClient.class);
        b.bind(LlmClientDefault.DeepLlmClient.class).to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClientDefault.ThinkingLlmClient.class)
            .to(LlmClientDefault.ThinkingLlmClient.class);
        b.bind(LlmClient.class).id("fast").to(c ->
            new com.jujin.agent.llm.LlmClientRouter(
                com.jujin.agent.llm.LlmTier.FAST,
                c.get(LlmClientDefault.FastLlmClient.class),
                c.get(com.jujin.agent.llm.LlmSettingsSource.class))).primary();
        b.bind(LlmClient.class).id("deep").to(c ->
            new com.jujin.agent.llm.LlmClientRouter(
                com.jujin.agent.llm.LlmTier.DEEP,
                c.get(LlmClientDefault.DeepLlmClient.class),
                c.get(com.jujin.agent.llm.LlmSettingsSource.class)));
        b.bind(LlmClient.class).id("thinking").to(c ->
            new com.jujin.agent.llm.LlmClientRouter(
                com.jujin.agent.llm.LlmTier.THINKING,
                c.get(LlmClientDefault.ThinkingLlmClient.class),
                c.get(com.jujin.agent.llm.LlmSettingsSource.class)));

        // ── LLM health check (aggregated at /health) ─────────
        // 就绪态每次探测从容器级联现算（含运行时补 key，无需重启；旧实现 bind 期快照）。
        // 框架 HttpModule 已有一个无 id 的默认 HealthCheck；这里显式 id("analysis")
        // + primary()，类型注入仍选中本实现，而 BindingIndex 不会再把它当
        // “两个匿名绑定”报 WARN（框架对带显式 id 的多绑定只记 INFO）。
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).id("analysis").to(c ->
            new AnalysisHealthCheck(c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class))).primary();
        b.bind(com.jujin.agent.llm.LlmHealthProbe.class).to(
            com.jujin.agent.llm.LlmHealthProbe.class);
    }
}
