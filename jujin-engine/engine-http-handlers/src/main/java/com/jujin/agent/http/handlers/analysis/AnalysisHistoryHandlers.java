package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.engine.DiagnosisEngine;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.decode;

/**
 * History routes for diagnosis records.
 */
public final class AnalysisHistoryHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisHistoryHandlers.class);

    private AnalysisHistoryHandlers() {}

    public static final class HistoryRange implements RouteHandler {
        private final DiagnosisStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public HistoryRange(@Inject DiagnosisStorePort store,
                            @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String from = queryParam(ctx, "from"); String to = queryParam(ctx, "to");
            LocalDate f = dateParam(from, MarketTime.today().minusDays(7), "from");
            LocalDate t = dateParam(to, MarketTime.today(), "to");
            ctx.sendJson(200, store.queryRange(requestAccounts.id(), f, t, 50).stream()
                .map(com.jujin.agent.http.dto.AnalysisViews::historyRow).toList());
        }
    }

    /** Cross-stock comparison — GET /api/compare?codes=600519,000858 */
    public static final class Compare implements RouteHandler {

        private final DiagnosisEngine graph;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Compare(@Inject DiagnosisEngine graph,
                       @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 codes 参数");
            }
            String[] codes = raw.split(",");
            // 与批量诊断共用同一条上限（曾经两处各写 10，必然漂移）
            com.jujin.agent.http.AnalysisLimits.requireDiagnosisBatch(codes.length, "跨股对比");
            Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<com.jujin.agent.http.dto.AnalysisViews.ResultRow>();
            for (String code : codes) {
                try {
                    var r = graph.diagnose(requestAccounts.id(), code.trim(), mkt, null, null);
                    results.add(new com.jujin.agent.http.dto.AnalysisViews.ResultRow(
                        r.ticker(), r.tickerName(), r.decision().name(),
                        r.confidence(), r.calibratedConfidence(), r.calibrationApplied(),
                        r.position(), null));
                } catch (Exception e) {
                    LOG.warn("Compare failed for {}: {}", code, e.getMessage());
                    results.add(new com.jujin.agent.http.dto.AnalysisViews.ResultRow(
                        code, null, null, null, null, null, null, "诊断失败"));
                }
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.AnalysisViews.Compare(results));
        }
    }
}
