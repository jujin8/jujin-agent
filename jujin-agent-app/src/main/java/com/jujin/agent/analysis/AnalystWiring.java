package com.jujin.agent.analysis;

import com.jujin.agent.analyst.engine.DiagnosisReplayService;

import com.jujin.agent.analyst.core.SearchRouter;

import com.jujin.agent.analyst.graph.GraphSetup;

import com.jujin.agent.analyst.node.ReflectionEngine;

import com.jujin.agent.analyst.graph.QualityGuard;

import com.jujin.agent.analyst.node.DataAssembler;

import com.jujin.agent.analyst.node.PmDecider;

import com.jujin.agent.analyst.node.TradePlanner;

import com.jujin.agent.analyst.node.PlanMaker;

import com.jujin.agent.analyst.engine.DiagnosisEngine;

import com.jujin.agent.analyst.graph.AnalyseGraph;

import com.jujin.agent.analyst.graph.CompletenessGate;

import com.jujin.agent.analyst.llm.LlmClientDefault;

import com.jujin.agent.analyst.llm.LlmClient;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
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
        b.contribute(Analyst.class).add(AnalystMarket.class);
        b.contribute(Analyst.class).add(AnalystFundamentals.class);
        b.contribute(Analyst.class).add(AnalystSentiment.class);
        b.contribute(Analyst.class).add(AnalystNews.class);
        b.contribute(Analyst.class).add(AnalystPolicy.class);
        b.contribute(Analyst.class).add(AnalystLockup.class);
        b.contribute(Analyst.class).add(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(DiagnosisEngine.class).to(AnalyseGraph.class);
        // 能力层只依赖端口：挡在具体图后面，工具契约才能离线验证
        b.bind(com.jujin.agent.analyst.engine.DiagnosisPort.class)
            .to(c -> com.jujin.agent.analyst.engine.DiagnosisPort.of(
                c.get(com.jujin.agent.analyst.engine.DiagnosisEngine.class)));
        b.bind(PlanMaker.class).to(PlanMaker.class);
        b.bind(TradePlanner.class).to(TradePlanner.class);
        b.bind(PmDecider.class).to(PmDecider.class);
        b.bind(DataAssembler.class).to(DataAssembler.class);
        b.bind(QualityGuard.class).to(QualityGuard.class);
        b.bind(ReflectionEngine.class).to(ReflectionEngine.class);
        b.bind(GraphSetup.class).to(GraphSetup.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(LlmClientDefault.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(LlmClientDefault.ThinkingLlmClient.class);

        // ── LLM health check (aggregated at /health) ─────────
        // 就绪态每次探测从容器级联现算（含运行时补 key，无需重启；旧实现 bind 期快照）
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).to(c ->
            new AnalysisHealthCheck(c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class))).primary();
    }
}
