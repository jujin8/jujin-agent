package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.assess.core.InvestStyle;

import com.jujin.agent.assess.core.DiagnosisFreshness;

import com.jujin.agent.assess.assembly.PipelineAssembly;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisStorePort;

import com.jujin.agent.storage.*;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.investStyleParam;
import static com.jujin.agent.http.support.ApiSupport.marketParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.decode;
import com.jujin.agent.storage.Market;
import com.jujin.agent.account.port.WatchlistPort;

/**
 * Batch diagnosis and rerun routes.
 */
public final class AnalysisDiagnosisHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisDiagnosisHandlers.class);

    private AnalysisDiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final WatchlistPort wl;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public BatchDiagnose(@Inject DiagnosisEngine graph, @Inject WatchlistPort wl,
                             @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.wl = wl; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // {market} 无约束时 GET batch/status 落入本路由（market="status"）→ 400 而非 500
            String marketStr = pathVar(ctx, "market");
            Market m = marketParam(marketStr);
            var stocks = wl.load(requestAccounts.id(), m);
            // 上限统一在 AnalysisLimits（批量诊断与跨股对比共用一个真相）
            com.jujin.agent.http.AnalysisLimits.requireDiagnosisBatch(stocks.size(), "自选股批量诊断");
            String mode = queryParam(ctx, "mode");
            var results = new ArrayList<com.jujin.agent.http.dto.AnalysisViews.ResultRow>();
            for (String code : stocks) {
                try {
                    var r = "light".equals(mode) ? graph.diagnoseLight(requestAccounts.id(), code, m, null, null)
                        : graph.diagnose(requestAccounts.id(), code, m, null, null);
                    results.add(new com.jujin.agent.http.dto.AnalysisViews.ResultRow(
                        r.ticker(), r.tickerName(), r.decision().name(),
                        r.confidence(), r.calibratedConfidence(), r.calibrationApplied(),
                        r.position(), null));
                } catch (Exception e) {
                    LOG.warn("Batch diagnose failed for {}: {}", code, e.getMessage());
                    results.add(new com.jujin.agent.http.dto.AnalysisViews.ResultRow(
                        code, null, null, null, null, null, null, "诊断失败"));
                }
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.AnalysisViews.BatchResult(
                m.name(), results.size(), results));
        }
    }

    public static final class ReRun implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStorePort store;
        private final PipelineAssembly assembly;
        private final DiagnosisFreshness freshness;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public ReRun(@Inject DiagnosisEngine graph, @Inject DiagnosisStorePort store,
                     @Inject PipelineAssembly assembly, @Inject DiagnosisFreshness freshness,
                     @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.store = store;
            this.assembly = assembly; this.freshness = freshness;
            this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            String mode = queryParam(ctx, "mode");
            // 尊重画像：rerun 前按传入 investStyle 执行并按同 style + 指纹入库，
            // 使后续常规请求（同股同风格同日）可正常命中缓存
            String investStyle = investStyleParam(queryParam(ctx, "investStyle"));
            Market market = Market.detect(code);
            var result = "light".equals(mode) ? graph.diagnoseLight(requestAccounts.id(), code, market, null, investStyle)
                : graph.diagnose(requestAccounts.id(), code, market, null, investStyle);
            Optional<String> fp = freshness.fingerprint(requestAccounts.id(), code, market,
                InvestStyle.of(investStyle), assembly.getDagJson(),
                assembly.debateRounds(), assembly.riskRounds(), mode);
            store.save(requestAccounts.id(), result, market, investStyle, fp.orElse(null));
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(),
                "calibratedConfidence", result.calibratedConfidence(),
                "calibrationApplied", result.calibrationApplied(),
                "calibrationSamples", result.calibrationSamples(),
                "position", result.position()));
        }
    }
}
