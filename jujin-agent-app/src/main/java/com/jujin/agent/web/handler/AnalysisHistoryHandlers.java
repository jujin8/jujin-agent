package com.jujin.agent.web.handler;

import com.jujin.agent.analyst.engine.DiagnosisEngine;
import com.jujin.agent.analyst.store.DiagnosisStoreV2;
import com.jujin.agent.data.Market;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.dateParam;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;

/**
 * History routes for diagnosis records.
 */
public final class AnalysisHistoryHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisHistoryHandlers.class);

    private AnalysisHistoryHandlers() {}

    public static final class HistoryRange implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public HistoryRange(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String from = queryParam(ctx, "from"); String to = queryParam(ctx, "to");
            LocalDate f = dateParam(from, LocalDate.now().minusDays(7), "from");
            LocalDate t = dateParam(to, LocalDate.now(), "to");
            ctx.sendJson(200, store.queryRange(f, t, 50));
        }
    }

    /** Cross-stock comparison — GET /api/compare?codes=600519,000858 */
    public static final class Compare implements RouteHandler {

        private final DiagnosisEngine graph;
        public Compare(@Inject DiagnosisEngine graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 codes 参数");
            }
            String[] codes = raw.split(",");
            // 与批量诊断共用同一条上限（曾经两处各写 10，必然漂移）
            com.jujin.agent.web.AnalysisLimits.requireDiagnosisBatch(codes.length, "跨股对比");
            Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<Map<String, Object>>();
            for (String code : codes) {
                try {
                    var r = graph.diagnose(code.trim(), mkt);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    LOG.warn("Compare failed for {}: {}", code, e.getMessage());
                    results.add(Map.of("code", code, "error", (Object) "诊断失败"));
                }
            }
            ctx.sendJson(200, Map.of("stocks", results));
        }
    }
}
