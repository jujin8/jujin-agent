package com.jujin.agent.migration;

import com.jujin.agent.data.IndexCatalog;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.MarketDailyStore.SnapshotRow;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.PoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 指数宇宙清理 — 把基准指数代码从交易数据中移除：
 * <ul>
 *   <li>H2：删除 {@code precomputed_factors}/{@code tech_indicators}/{@code stock_daily_meta}
 *       中指数代码的行（指数只作收益基准，不参与评分/回测交易）</li>
 *   <li>market 库：逐日解码 daily_chunk，过滤指数行后重写</li>
 * </ul>
 * 幂等，可重跑。
 */
public final class IndexUniverseCleanup {

    private static final Logger LOG = LoggerFactory.getLogger(IndexUniverseCleanup.class);

    private IndexUniverseCleanup() {}

    public static void main(String[] args) throws Exception {
        cleanup(args.length > 0 ? Path.of(args[0]) : StoragePaths.ROOT);
    }

    public static void cleanup(Path appDir) throws Exception {
        // 三库→两库合并后预计算表并入 store/fundamentals（修复：旧路径操作过期数据）
        String precomputedUrl = System.getProperty("cleanup.precomputedUrl",
            "jdbc:h2:file:" + appDir.resolve(com.jujin.agent.data.StoragePaths.STORE_FUNDAMENTALS)
                + ";AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0");

        // ── 1. H2 删除指数行 ──
        try (Connection c = DriverManager.getConnection(precomputedUrl, "sa", "")) {
            for (String code : IndexCatalog.CN_BENCHMARK_CODES) {
                for (String table : new String[]{"precomputed_factors", "tech_indicators", "stock_daily_meta"}) {
                    int n = c.createStatement().executeUpdate(
                        "DELETE FROM " + table + " WHERE code = '" + code + "'");
                    if (n > 0) LOG.info("deleted {} rows from {} for index {}", n, table, code);
                }
            }
        }

        // ── 2. daily_chunk 过滤指数行 ──
        var db = DatabaseBuilder.from(PoolConfig.defaults(
            System.getProperty("cleanup.marketUrl", MarketDailyStore.jdbcUrl(appDir)),
            "sa", "")).build();
        var store = new MarketDailyStore(db);
        List<LocalDate> dates = db.query("SELECT as_of FROM daily_chunk ORDER BY as_of")
            .list(LocalDate.class);
        int rewritten = 0, removed = 0;
        for (LocalDate d : dates) {
            var rows = store.getDailyChunk(d).orElse(null);
            if (rows == null) continue;
            var filtered = new ArrayList<SnapshotRow>(rows.size());
            for (var e : rows.entrySet()) {
                if (!IndexCatalog.isCnBenchmark(e.getKey())) filtered.add(e.getValue());
            }
            if (filtered.size() != rows.size()) {
                store.upsertDailyChunk(d, filtered);
                rewritten++;
                removed += rows.size() - filtered.size();
            }
        }
        LOG.info("daily_chunk cleaned: {} days rewritten, {} index rows removed", rewritten, removed);
        db.close();
    }
}
