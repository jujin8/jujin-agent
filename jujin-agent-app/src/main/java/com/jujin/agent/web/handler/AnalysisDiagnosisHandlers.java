package com.jujin.agent.web.handler;

import com.jujin.agent.analyst.*;
import com.jujin.agent.data.*;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;

import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;

/**
 * Batch diagnosis and rerun routes.
 */
public final class AnalysisDiagnosisHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisDiagnosisHandlers.class);

    private AnalysisDiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {
        /** 批量诊断上限 — 每只股票一次完整 LLM 诊断，无上限可数小时+高额费用。 */
        private static final int MAX_BATCH_DIAGNOSE = 10;

        private final DiagnosisEngine graph;
        private final WatchlistStore wl;
        public BatchDiagnose(@Inject DiagnosisEngine graph, @Inject WatchlistStore wl) {
            this.graph = graph; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            // 修复：{market} 无约束时 GET batch/status 落入本路由（market="status"）→ 400 而非 500
            String marketStr = pathVar(ctx, "market");
            Market m;
            try {
                m = Market.valueOf(marketStr.toUpperCase());
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", "invalid market: " + marketStr + " (可选 CN/US/HK)"));
                return;
            }
            var stocks = wl.load(m);
            if (stocks.size() > MAX_BATCH_DIAGNOSE) {
                ctx.sendJson(400, Map.of("error",
                    "自选股数量 " + stocks.size() + " 超限（最多 " + MAX_BATCH_DIAGNOSE
                        + "）——每只一次完整 LLM 诊断，请分批或改用批量评分"));
                return;
            }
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
        private final DiagnosisStoreV2 store;
        private final GraphSetup graphSetup;
        private final DiagnosisFreshness freshness;
        public ReRun(@Inject DiagnosisEngine graph, @Inject DiagnosisStoreV2 store,
                     @Inject GraphSetup graphSetup, @Inject DiagnosisFreshness freshness) {
            this.graph = graph; this.store = store;
            this.graphSetup = graphSetup; this.freshness = freshness;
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
            store.save(result, market, investStyle, fp.orElse(null));
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
        }
    }
}
