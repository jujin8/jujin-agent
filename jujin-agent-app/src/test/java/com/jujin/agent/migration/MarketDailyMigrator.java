package com.jujin.agent.migration;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.MarketDailyStore.SnapshotRow;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.PoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次性迁移工具：把预计算库的 {@code stock_daily_meta} + K 线文件 → market 库的
 * {@code daily_chunk}（按交易日打包），并把 {@code market_context} 复制过去。
 *
 * <p>迁移后回测热路径全部走 market 库（单日一个 BLOB），旧库只作回退读取。
 * 运行前提：后端已停止（旧库无活动连接）。幂等 — chunk 按日期 MERGE 覆盖，可重跑。
 *
 * <pre>
 * mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.migration.MarketDailyMigrator
 * </pre>
 */
public final class MarketDailyMigrator {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDailyMigrator.class);

    /** 批次窗口：每批 ~6 个月，内存约 100MB（180 天 × 5400 只）。 */
    private static final int BATCH_DAYS = 180;

    private MarketDailyMigrator() {}

    public static void main(String[] args) throws Exception {
        migrate(args.length > 0 ? Path.of(args[0]) : StoragePaths.ROOT);
    }

    public static void migrate(Path appDir) throws Exception {
        // 三库→两库合并后源表（market_context 等）并入 store/fundamentals（修复：旧 precomputed 路径已失效）
        String oldUrl = System.getProperty("migrate.oldUrl",
            "jdbc:h2:file:" + appDir.resolve(com.jujin.agent.data.StoragePaths.STORE_FUNDAMENTALS)
                + ";AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0");
        String marketUrl = System.getProperty("migrate.marketUrl",
            MarketDailyStore.jdbcUrl(appDir));

        var klineStore = new KlineStore(appDir, new AdjFactorStore(appDir));
        var marketDb = DatabaseBuilder.from(
            PoolConfig.defaults(marketUrl, "sa", ""))
            .build();
        var marketStore = new MarketDailyStore(marketDb);

        try (Connection old = DriverManager.getConnection(oldUrl, "sa", "")) {
            // 代码清单
            var codes = new ArrayList<String>();
            try (var rs = old.createStatement().executeQuery(
                    "SELECT DISTINCT code FROM stock_daily_meta ORDER BY code")) {
                while (rs.next()) codes.add(rs.getString(1));
            }
            LOG.info("stock_daily_meta codes: {}", codes.size());

            // 日期范围
            LocalDate from = LocalDate.of(2020, 1, 1);
            LocalDate to = LocalDate.of(2030, 1, 1);
            try (var rs = old.createStatement().executeQuery(
                    "SELECT MIN(as_of), MAX(as_of) FROM stock_daily_meta")) {
                if (rs.next() && rs.getDate(1) != null) {
                    from = rs.getDate(1).toLocalDate();
                    to = rs.getDate(2).toLocalDate();
                }
            }
            LOG.info("migrating [{}, {}]", from, to);

            long totalRows = 0;
            LocalDate batchStart = from;
            while (!batchStart.isAfter(to)) {
                LocalDate batchEnd = batchStart.plusDays(BATCH_DAYS);
                if (batchEnd.isAfter(to)) batchEnd = to;

                var rowsByDate = new HashMap<LocalDate, ArrayList<SnapshotRow>>();
                int codeCount = 0;
                for (String code : codes) {
                    codeCount++;
                    var metaRows = new ArrayList<MetaLine>();
                    try (var ps = old.prepareStatement(
                            "SELECT as_of, is_st, tradeable, liquid, close_price, open_price"
                            + " FROM stock_daily_meta WHERE code = ? AND as_of BETWEEN ? AND ?"
                            + " ORDER BY as_of")) {
                        ps.setString(1, code);
                        ps.setObject(2, batchStart);
                        ps.setObject(3, batchEnd);
                        try (var rs = ps.executeQuery()) {
                            while (rs.next()) {
                                metaRows.add(new MetaLine(
                                    rs.getObject(1, LocalDate.class),
                                    rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4),
                                    rs.getDouble(5), rs.getDouble(6)));
                            }
                        }
                    }
                    if (metaRows.isEmpty()) continue;

                    // 该股票本批次 K 线（一次读入内存）
                    Map<LocalDate, KLineBar> barMap = new HashMap<>();
                    for (var b : klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                            batchStart.minusDays(2), batchEnd.plusDays(2))) {
                        barMap.put(b.date(), b);
                    }
                    for (var m : metaRows) {
                        var bar = barMap.get(m.asOf);
                        double close = m.close;
                        double open = m.open;
                        double high = 0, low = 0, amount = 0;
                        long volume = 0;
                        if (bar != null) {
                            close = bar.close().doubleValue();
                            open = bar.open().doubleValue();
                            high = bar.high().doubleValue();
                            low = bar.low().doubleValue();
                            volume = bar.volume();
                            amount = bar.amount().doubleValue();
                        }
                        rowsByDate.computeIfAbsent(m.asOf, k -> new ArrayList<>())
                            .add(new SnapshotRow(code, m.asOf, m.isSt, m.tradeable, m.liquid,
                                close, open, high, low, volume, amount));
                    }
                    if (codeCount % 500 == 0) {
                        LOG.info("  batch [{}, {}]: {}/{} codes, {} date-rows in memory",
                            batchStart, batchEnd, codeCount, codes.size(),
                            rowsByDate.values().stream().mapToInt(List::size).sum());
                    }
                }

                // 写本批次全部日期的 chunk
                var dates = new ArrayList<>(rowsByDate.keySet());
                dates.sort(LocalDate::compareTo);
                for (LocalDate d : dates) {
                    var rows = rowsByDate.get(d);
                    marketStore.upsertDailyChunk(d, rows);
                    totalRows += rows.size();
                }
                LOG.info("  batch [{}, {}] done: {} trading days, {} rows written",
                    batchStart, batchEnd, dates.size(),
                    dates.stream().mapToLong(d -> rowsByDate.get(d).size()).sum());

                batchStart = batchEnd.plusDays(1);
            }

            // market_context 复制
            int ctxCount = 0;
            try (var rs = old.createStatement().executeQuery(
                    "SELECT as_of, timing_score, drawdown_60d, trend_regime, benchmark_change,"
                    + " CAST(sector_heat_json AS VARCHAR) FROM market_context ORDER BY as_of")) {
                while (rs.next()) {
                    String sectorJson = rs.getString(6);
                    marketStore.upsertMarketContext(new PrecomputedFactorStore.MarketContextRow(
                        rs.getObject(1, LocalDate.class),
                        rs.getDouble(2), rs.getDouble(3), rs.getInt(4), rs.getDouble(5),
                        sectorJson == null ? Map.of()
                            : PrecomputedFactorStore.deserializeSectorHeat(sectorJson)));
                    ctxCount++;
                }
            }

            LOG.info("Migration complete: {} snapshot rows, {} market contexts",
                totalRows, ctxCount);
        }
        marketDb.close();
    }

    private record MetaLine(LocalDate asOf, boolean isSt, boolean tradeable, boolean liquid,
                            double close, double open) {}
}
