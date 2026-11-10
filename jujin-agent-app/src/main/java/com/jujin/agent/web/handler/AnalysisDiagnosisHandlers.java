package com.jujin.agent.web.handler;

import com.jujin.agent.assess.core.InvestStyleProfile;

import com.jujin.agent.assess.core.DiagnosisFreshness;

import com.jujin.agent.assess.graph.GraphSetup;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisStore;

import com.jujin.agent.storage.*;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.marketParam;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.account.WatchlistStore;

/**
 * Batch diagnosis and rerun routes.
 */
public final class AnalysisDiagnosisHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisDiagnosisHandlers.class);

    private AnalysisDiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {

        private final DiagnosisEngine graph;
        private final WatchlistStore wl;
        public BatchDiagnose(@Inject DiagnosisEngine graph, @Inject WatchlistStore wl) {
            this.graph = graph; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            // {market} 无约束时 GET batch/status 落入本路由（market="status"）→ 400 而非 500
            String marketStr = pathVar(ctx, "market");
            Market m = marketParam(marketStr);
            var stocks = wl.load(m);
            // 上限统一在 AnalysisLimits（批量诊断与跨股对比共用一个真相）
            com.jujin.agent.web.AnalysisLimits.requireDiagnosisBatch(stocks.size(), "自选股批量诊断");
            String mode = queryParam(ctx, "mode");
            var results = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var r = "light".equals(mode) ? graph.diagnoseLight(code, m)
                        : graph.diagnose(code, m);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    LOG.warn("Batch diagnose failed for {}: {}", code, e.getMessage());
                    results.add(Map.of("code", code, "error", "诊断失败"));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", results.size(), "results", results));
        }
    }

    public static final class ReRun implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStore store;
        private final GraphSetup graphSetup;
        private final DiagnosisFreshness freshness;
        private final com.jujin.agent.market.account.AccountStore accounts;
        public ReRun(@Inject DiagnosisEngine graph, @Inject DiagnosisStore store,
                     @Inject GraphSetup graphSetup, @Inject DiagnosisFreshness freshness,
                     @Inject com.jujin.agent.market.account.AccountStore accounts) {
            this.graph = graph; this.store = store;
            this.graphSetup = graphSetup; this.freshness = freshness;
            this.accounts = accounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            String mode = queryParam(ctx, "mode");
            // 尊重画像：rerun 前按传入 investStyle 执行并按同 style + 指纹入库，
            // 使后续常规请求（同股同风格同日）可正常命中缓存
            String investStyle = queryParam(ctx, "investStyle");
            if (investStyle == null || investStyle.isBlank()) investStyle = "value";
            Market market = Market.detect(code);
            var result = "light".equals(mode) ? graph.diagnoseLight(code, market, null, investStyle)
                : graph.diagnose(code, market, null, investStyle);
            Optional<String> fp = freshness.fingerprint(code, market,
                InvestStyleProfile.of(investStyle), graphSetup.getDagJson(),
                graphSetup.debateRounds(), graphSetup.riskRounds(), mode);
            store.save(accounts.currentId(), result, market, investStyle, fp.orElse(null));
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
        }
    }
}
