package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.model.FinIndicator;
import com.jujin.agent.storage.port.FundamentalStorePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** cloud 共享财报读端口；读取 active ingest 版本，不直接读本地 SQLite。 */
public final class PostgresFundamentalStore implements FundamentalStorePort {

    private static final String DATASET = "reference.fin_data";
    private final Database db;
    private final CloudDataVersionStore versions;

    @Inject
    public PostgresFundamentalStore(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    @Override
    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        var active = versions.active(DATASET);
        if (active.isEmpty()) return List.of();
        try {
            var rows = db.query("""
                    SELECT report_date, announce_date, revenue, net_profit, roe, eps, bps,
                           gross_margin, net_margin, debt_ratio, current_ratio,
                           revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
                      FROM cloud_fin_data
                     WHERE code = ? AND ingest_id = ?
                       AND COALESCE(announce_date,
                           CASE WHEN EXTRACT(MONTH FROM report_date)::int = 3
                                      AND EXTRACT(DAY FROM report_date)::int = 31 THEN report_date + 30
                                WHEN EXTRACT(MONTH FROM report_date)::int = 6
                                      AND EXTRACT(DAY FROM report_date)::int = 30 THEN report_date + 62
                                WHEN EXTRACT(MONTH FROM report_date)::int = 9
                                      AND EXTRACT(DAY FROM report_date)::int = 30 THEN report_date + 31
                                WHEN EXTRACT(MONTH FROM report_date)::int = 12
                                      AND EXTRACT(DAY FROM report_date)::int = 31 THEN report_date + 120
                                ELSE report_date + ? END) <= ?
                     ORDER BY report_date DESC
                     LIMIT ?
                    """, code, active.get().ingestId(), publishLagDays, asOf,
                Math.max(1, maxQuarters)).list(Row.class);
            var out = new ArrayList<String>();
            for (Row row : rows) out.add(formatAsJsonl(row));
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    @Override
    public void append(String code, List<FinIndicator> indicators) {
        if (indicators == null || indicators.isEmpty()) return;
        long ingestId = versions.ensureLiveIngest(DATASET, "live:fundamentals").ingestId();
        for (var ind : indicators) {
            if (ind.reportDate() == null || ind.reportDate().length() < 10) continue;
            LocalDate reportDate = LocalDate.parse(ind.reportDate().substring(0, 10));
            LocalDate announceDate = ind.noticeDate() != null && ind.noticeDate().length() >= 10
                ? LocalDate.parse(ind.noticeDate().substring(0, 10)) : null;
            db.execute("""
                INSERT INTO cloud_fin_data
                    (code, report_date, announce_date, revenue, net_profit, roe, eps, bps,
                     gross_margin, net_margin, debt_ratio, current_ratio,
                     revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity, ingest_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (code, report_date, ingest_id) DO UPDATE SET
                    announce_date = EXCLUDED.announce_date,
                    revenue = EXCLUDED.revenue,
                    net_profit = EXCLUDED.net_profit,
                    roe = EXCLUDED.roe,
                    eps = EXCLUDED.eps,
                    bps = EXCLUDED.bps,
                    gross_margin = EXCLUDED.gross_margin,
                    net_margin = EXCLUDED.net_margin,
                    debt_ratio = EXCLUDED.debt_ratio,
                    current_ratio = EXCLUDED.current_ratio,
                    revenue_yoy = EXCLUDED.revenue_yoy,
                    profit_yoy = EXCLUDED.profit_yoy,
                    op_cf_ps = EXCLUDED.op_cf_ps,
                    total_assets = EXCLUDED.total_assets,
                    total_equity = EXCLUDED.total_equity
                """, code, reportDate, announceDate, ind.revenue(), ind.netProfit(), ind.roe(),
                ind.eps(), ind.bps(), ind.grossMargin(), ind.netMargin(), ind.debtRatio(),
                ind.currentRatio(), ind.revenueYoy(), ind.netProfitYoy(), ind.opCashFlowPerShare(),
                ind.totalAssets(), ind.totalEquity(), ingestId);
        }
    }

    @Override
    public void patchLatest(String code, java.util.Map<String, Double> fields) {
        if (fields == null || fields.isEmpty()) return;
        var active = versions.active(DATASET);
        if (active.isEmpty()) return;
        var allowed = List.of("roe", "gross_margin", "net_margin", "debt_ratio", "current_ratio");
        var sets = allowed.stream().filter(k -> fields.get(k) != null)
            .map(k -> k + " = ?").toList();
        if (sets.isEmpty()) return;
        var args = new ArrayList<Object>();
        for (String key : allowed) {
            if (fields.get(key) != null) args.add(fields.get(key));
        }
        args.add(code);
        args.add(active.get().ingestId());
        db.execute("UPDATE cloud_fin_data SET " + String.join(", ", sets)
            + " WHERE code = ? AND ingest_id = ? AND report_date = "
            + "(SELECT MAX(report_date) FROM cloud_fin_data WHERE code = ? AND ingest_id = ?)",
            appendArgs(args, code, active.get().ingestId()));
    }

    private static Object[] appendArgs(List<Object> base, Object... tail) {
        var out = new Object[base.size() + tail.length];
        for (int i = 0; i < base.size(); i++) out[i] = base.get(i);
        System.arraycopy(tail, 0, out, base.size(), tail.length);
        return out;
    }

    @Override
    public java.util.Optional<LocalDate> earliestDate(String code) {
        return versions.active(DATASET).flatMap(a -> db.query(
                "SELECT MIN(report_date) AS d FROM cloud_fin_data WHERE code = ? AND ingest_id = ?",
                code, a.ingestId()).one(Row.class).map(r -> r.asLocalDate("d")));
    }

    private static String formatAsJsonl(Row r) {
        var sb = new StringBuilder(256);
        sb.append("{\"reportDate\":\"").append(r.asLocalDate("report_date")).append("\"");
        var announce = r.asLocalDate("announce_date");
        if (announce != null) sb.append(",\"announceDate\":\"").append(announce).append("\"");
        append(sb, "revenue", r.asBigDecimal("revenue"));
        append(sb, "netProfit", r.asBigDecimal("net_profit"));
        append(sb, "roe", r.asBigDecimal("roe"));
        append(sb, "eps", r.asBigDecimal("eps"));
        append(sb, "bps", r.asBigDecimal("bps"));
        append(sb, "grossMargin", r.asBigDecimal("gross_margin"));
        append(sb, "netMargin", r.asBigDecimal("net_margin"));
        append(sb, "debtRatio", r.asBigDecimal("debt_ratio"));
        append(sb, "currentRatio", r.asBigDecimal("current_ratio"));
        append(sb, "revenueYoy", r.asBigDecimal("revenue_yoy"));
        append(sb, "netProfitYoy", r.asBigDecimal("profit_yoy"));
        append(sb, "opCashFlowPerShare", r.asBigDecimal("op_cf_ps"));
        append(sb, "totalAssets", r.asBigDecimal("total_assets"));
        append(sb, "totalEquity", r.asBigDecimal("total_equity"));
        sb.append('}');
        return sb.toString();
    }

    private static void append(StringBuilder sb, String key, BigDecimal value) {
        sb.append(",\"").append(key).append("\":")
            .append(value == null ? "0" : value.toPlainString());
    }
}
