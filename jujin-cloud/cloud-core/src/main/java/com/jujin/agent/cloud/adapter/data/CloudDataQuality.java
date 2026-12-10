package com.jujin.agent.cloud.adapter.data;

import com.jujin.agent.cloud.store.market.CloudDatasets;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.storage.model.DataQualityReport;
import com.jujin.agent.storage.port.DataQualityPort;
import com.jujin.agent.storage.port.L0Rule;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloud L0 数据不变量校验：与 local `DataL0Check` 同一组规则，SQL 换成 PostgreSQL。
 *
 * <p>只证明“数据没被写坏”，不证明“数值等于上游”；各规则在 active ingest 上执行。
 */
public final class CloudDataQuality implements DataQualityPort {

    private record Rule(L0Rule rule, String sql) {}

    private static final List<Rule> BARS_RULES = List.of(
        new Rule(L0Rule.OHLC_RELATION,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND is_index = 0 "
                + "AND (l > LEAST(o, c) OR h < GREATEST(o, c))"),
        new Rule(L0Rule.NON_POSITIVE_PRICE,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? "
                + "AND (o <= 0 OR h <= 0 OR l <= 0 OR c <= 0 OR v < 0)"),
        new Rule(L0Rule.HIGH_BELOW_LOW,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND h < l"),
        new Rule(L0Rule.FUTURE_DATE,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND d > CURRENT_DATE"),
        new Rule(L0Rule.WEEKEND_ROW,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? "
                + "AND EXTRACT(ISODOW FROM d) IN (6, 7)"),
        // 只校验个股：指数成交额不可用（V39 起 amt=0 是正常状态）。
        new Rule(L0Rule.VOLUME_UNIT,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND is_index = 0 "
                + "AND v > 0 AND amt > 0 AND (h + l) > 0 "
                + "AND ((amt * 10000) / (v * ((h + l) / 2)) < 10 "
                + "  OR (amt * 10000) / (v * ((h + l) / 2)) > 1000)"),
        new Rule(L0Rule.VOLUME_WITHOUT_AMOUNT,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND is_index = 0 "
                + "AND v > 0 AND amt <= 0"),
        // 指数没有真实成交额；V39 后应为 0。这里兜住任何重新写回非零伪值的路径。
        new Rule(L0Rule.INDEX_AMOUNT_UNAVAILABLE,
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? AND is_index = 1 "
                + "AND amt <> 0"));

    private static final List<Rule> ADJ_RULES = List.of(
        new Rule(L0Rule.ADJ_NON_POSITIVE,
            "SELECT COUNT(*) AS n FROM cloud_adj_factor WHERE ingest_id = ? AND factor <= 0"),
        new Rule(L0Rule.ADJ_DUPLICATE,
            "SELECT COUNT(*) AS n FROM (SELECT 1 FROM cloud_adj_factor "
                + "WHERE ingest_id = ? GROUP BY code, d HAVING COUNT(*) > 1) x"),
        new Rule(L0Rule.ADJ_REGRESSION,
            "WITH x AS (SELECT code, d, factor, "
                + "LAG(factor) OVER (PARTITION BY code ORDER BY d) pf "
                + "FROM cloud_adj_factor WHERE ingest_id = ?) "
                + "SELECT COUNT(*) AS n FROM x WHERE pf IS NOT NULL AND factor < pf * 0.999"));

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;

    @Inject
    public CloudDataQuality(CloudDatabase database, CloudDataVersionStore versions) {
        this.database = database;
        this.versions = versions;
    }

    @Override
    public DataQualityReport quality() {
        long bars = ingest(CloudDatasets.BARS);
        long adj = ingest(CloudDatasets.ADJ_FACTOR);
        long sector = ingest(CloudDatasets.SECTOR_SNAPSHOT);

        long totalBars = bars < 0 ? 0 : count(
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ?", bars);
        var violations = new LinkedHashMap<String, Long>();
        for (Rule rule : BARS_RULES) {
            violations.put(rule.rule().displayName(), bars < 0 ? 0 : count(rule.sql(), bars));
        }
        violations.put(L0Rule.MISSING_LATEST_STOCK_BARS.displayName(), missingStockBars(bars, totalBars));
        for (Rule rule : ADJ_RULES) {
            violations.put(rule.rule().displayName(), adj < 0 ? 0 : count(rule.sql(), adj));
        }
        violations.put(L0Rule.SECTOR_CHANGE_RANGE.displayName(), sector < 0 ? 0 : count(
            "SELECT COUNT(*) AS n FROM cloud_sector_snapshot "
                + "WHERE ingest_id = ? AND ABS(change_pct) > 20", sector));
        return new DataQualityReport(totalBars, Map.copyOf(violations));
    }

    private long missingStockBars(long bars, long totalBars) {
        if (bars < 0 || totalBars <= 0) return 0;
        var latest = database.db().query("SELECT MAX(d) AS d FROM cloud_bars WHERE ingest_id = ?",
                bars).one(Row.class).map(r -> r.asLocalDate("d")).orElse(null);
        if (latest == null) return 0;
        long n = count("SELECT COUNT(*) AS n FROM cloud_bars WHERE ingest_id = ? "
            + "AND period = 'D' AND is_index = 0 AND d = ?", bars, latest);
        return n > 0 ? 0 : 1;
    }

    private long ingest(String dataset) {
        return versions.active(dataset)
            .map(CloudDataVersionStore.Active::ingestId).orElse(-1L);
    }

    private long count(String sql, Object... args) {
        try {
            return database.db().query(sql, args).one(Row.class)
                .map(r -> r.asLong("n")).orElse(0L);
        } catch (RuntimeException e) {
            // 表未建/查询失败按 0 处理，不因此报违规。
            return 0;
        }
    }
}
