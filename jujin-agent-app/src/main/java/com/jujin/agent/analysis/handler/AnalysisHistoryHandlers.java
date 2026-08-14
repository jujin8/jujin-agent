package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.DiagnosisEngine;
import com.jujin.agent.analyst.DiagnosisStoreV2;
import com.jujin.agent.data.Market;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * History routes for diagnosis records.
 */
public final class AnalysisHistoryHandlers {

    private AnalysisHistoryHandlers() {}

    public static final class History implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public History(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            int limit = ctx.queryParam("limit").map(Integer::parseInt).orElse(10);
            ctx.sendJson(200, store.query(decode(pathVar(ctx, "code")), Math.min(limit, 50)));
        }
    }

    public static final class HistoryRange implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public HistoryRange(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String from = queryParam(ctx, "from"); String to = queryParam(ctx, "to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(7);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            ctx.sendJson(200, store.queryRange(f, t, 50));
        }
    }

    /** Cross-stock comparison — GET /api/compare?codes=600519,000858 */
    public static final class Compare implements RouteHandler {
        /** codes 数量上限 — 每只股票一次完整 LLM 诊断（2-5 分钟/只），无上限可数小时+高额费用。 */
        private static final int MAX_COMPARE_CODES = 10;

        private final DiagnosisEngine graph;
        public Compare(@Inject DiagnosisEngine graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                ctx.sendJson(400, Map.of("error", "codes required")); return;
            }
            String[] codes = raw.split(",");
            if (codes.length > MAX_COMPARE_CODES) {
                ctx.sendJson(400, Map.of("error",
                    "codes 数量超限（最多 " + MAX_COMPARE_CODES + " 个）——每只股票一次完整 LLM 诊断（2-5 分钟/只）"));
                return;
            }
            Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<Map<String, Object>>();
            for (String code : codes) {
                try {
                    var r = graph.diagnose(code.trim(), mkt);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    results.add(Map.of("code", code, "error", (Object) e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("stocks", results));
        }
    }
}
