package com.jujin.agent.web.handler;

import com.jujin.agent.analyst.DiagnosisEngine;
import com.jujin.agent.analyst.DiagnosisStoreV2;
import com.jujin.agent.data.Market;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.web.ApiSupport.badRequest;
import static com.jujin.agent.web.ApiSupport.dateParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;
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
        /** codes 数量上限 — 每只股票一次完整 LLM 诊断（2-5 分钟/只），无上限可数小时+高额费用。 */
        private static final int MAX_COMPARE_CODES = 10;

        private final DiagnosisEngine graph;
        public Compare(@Inject DiagnosisEngine graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 codes 参数");
            }
            String[] codes = raw.split(",");
            if (codes.length > MAX_COMPARE_CODES) {
                throw badRequest(
                    "codes 数量超限（最多 " + MAX_COMPARE_CODES + " 个）——每只股票一次完整 LLM 诊断（2-5 分钟/只）");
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
                    LOG.warn("Compare failed for {}: {}", code, e.getMessage());
                    results.add(Map.of("code", code, "error", (Object) "诊断失败"));
                }
            }
            ctx.sendJson(200, Map.of("stocks", results));
        }
    }
}
