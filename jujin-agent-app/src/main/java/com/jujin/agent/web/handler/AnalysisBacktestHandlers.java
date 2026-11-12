package com.jujin.agent.web.handler;

import com.jujin.agent.assess.engine.DiagnosisReplayService;
import com.jujin.agent.storage.Market;
import com.jujin.agent.account.WatchlistStore;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.dateParam;
import static com.jujin.agent.web.support.ApiSupport.marketParam;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;

/**
 * Backtest routes for AnalysisModule.
 */
public final class AnalysisBacktestHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisBacktestHandlers.class);

    private AnalysisBacktestHandlers() {}

    public static final class Backtest implements RouteHandler {
        private final DiagnosisReplayService bt;
        public Backtest(@Inject DiagnosisReplayService bt) { this.bt = bt; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = dateParam(fromStr, LocalDate.now().minusMonths(1), "from");
            LocalDate to = dateParam(toStr, LocalDate.now(), "to");
            Market market = Market.detect(code);
            if (market != Market.CN) {
                throw badRequest("回测仅支持 A 股");
            }
            var stats = bt.run(code, Market.CN, from, to);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("code", code); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "");
            resp.put("confidence", !stats.results().isEmpty() ? String.valueOf(stats.results().get(0).confidence()) : "0");
            resp.put("totalRuns", stats.totalRuns()); resp.put("wins", stats.wins());
            resp.put("losses", stats.losses());
            resp.put("winRate", String.format("%.1f%%", stats.winRate() * 100));
            resp.put("avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100));
            ctx.sendJson(200, resp);
        }
    }

    public static final class BatchBacktest implements RouteHandler {
        private final DiagnosisReplayService bt;
        private final WatchlistStore wl;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public BatchBacktest(@Inject DiagnosisReplayService bt, @Inject WatchlistStore wl,
                             @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.bt = bt; this.wl = wl; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = dateParam(fromStr, LocalDate.now().minusMonths(1), "from");
            LocalDate to = dateParam(toStr, LocalDate.now(), "to");
            var stocks = wl.load(requestAccounts.id(), m);
            // 回测同样是"每只股票跑完整诊断"（DiagnosisReplayService 逐交易日调 diagnoseWithDate），
            // 与批量诊断同一量级的成本，共用同一条上限；否则 10 只 × 30 天 = 300 次 full 诊断。
            com.jujin.agent.web.AnalysisLimits.requireDiagnosisBatch(stocks.size(), "自选股批量回测");

            var rows = new ArrayList<Map<String, Object>>();
            int totalWins = 0, totalRuns = 0;
            double totalReturn = 0;

            for (String code : stocks) {
                try {
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    totalRuns += stats.totalRuns();
                    totalWins += stats.wins();
                    totalReturn += stats.avgReturn() * stats.totalRuns();
                    rows.add(Map.of(
                        "code", code,
                        "decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "",
                        "runs", stats.totalRuns(), "wins", stats.wins(),
                        "winRate", String.format("%.1f%%", stats.winRate() * 100),
                        "avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100)));
                } catch (Exception e) {
                    LOG.warn("Replay failed for {}: {}", code, e.getMessage());
                    rows.add(Map.of("code", code, "error", "回测失败"));
                }
            }

            double overallWinRate = totalRuns > 0 ? (double) totalWins / totalRuns * 100 : 0;
            double overallReturn = totalRuns > 0 ? totalReturn / totalRuns : 0;

            var resp = new LinkedHashMap<String, Object>();
            resp.put("market", m.name()); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("stocks", rows.size());
            resp.put("totalRuns", totalRuns); resp.put("totalWins", totalWins);
            resp.put("overallWinRate", String.format("%.1f%%", overallWinRate));
            resp.put("overallReturn", String.format("%+.2f%%", overallReturn));
            resp.put("results", rows);
            ctx.sendJson(200, resp);
        }
    }

    public static final class BatchBacktestCsv implements RouteHandler {
        private final DiagnosisReplayService bt;
        private final WatchlistStore wl;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public BatchBacktestCsv(@Inject DiagnosisReplayService bt, @Inject WatchlistStore wl,
                                @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.bt = bt; this.wl = wl; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = dateParam(fromStr, LocalDate.now().minusMonths(1), "from");
            LocalDate to = dateParam(toStr, LocalDate.now(), "to");
            var sb = new StringBuilder("code,decision,runs,wins,winRate,avgReturn\n");
            for (String code : wl.load(requestAccounts.id(), m)) {
                try {
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    String dec = !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "";
                    sb.append(code).append(",").append(dec)
                        .append(",").append(stats.totalRuns()).append(",").append(stats.wins())
                        .append(",").append(String.format("%.1f%%", stats.winRate() * 100))
                        .append(",").append(String.format("%+.2f%%", stats.avgReturn() * 100))
                        .append("\n");
                } catch (Exception e) {
                    sb.append(code).append(",error,,,,\n");
                }
            }
            ctx.sendJson(200, Map.of("csv", sb.toString(), "count", wl.load(requestAccounts.id(), m).size()));
        }
    }
}
