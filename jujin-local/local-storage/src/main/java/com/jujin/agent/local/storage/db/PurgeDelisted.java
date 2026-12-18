package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * **清理退市/长停股** —— 它们没有任何交易价值，只占存储、拖慢全量统计。
 *
 * <h2>判定</h2>
 * 最后交易日早于 {@code cutoff}（默认今天 −180 天）→ 视为退市/长停。
 * 不按"有没有复权因子"判：复权因子缺失可能是采集问题，而"半年没有一根 K 线"
 * 是市场事实。
 *
 * <h2>清什么</h2>
 * 三个公开库（quote/reference/factor）里所有带 {@code code} 的表都清（无 code 的表如 {@code market_context} 不动）；
 * 同时从名录 {@code market/stocks.jsonl} 里移除，避免下次全量采集又拉回来。
 *
 * <h2>代价（要知道再决定）</h2>
 * 回测会因此产生**生存者偏差**：历史上退市的股票在当时是可交易的。
 * 所以本工具保留 {@code --keep-roster} 只清数据不清名录，
 * 以及 {@code --dry-run} 先看清单。
 *
 * <h2>用法</h2>
 * <pre>
 *   java -cp ... com.jujin.agent.local.storage.db.PurgeDelisted [--days=180] [--dry-run] [--keep-roster] [--vacuum]
 * </pre>
 */
public final class PurgeDelisted {

    private static final Logger LOG = LoggerFactory.getLogger(PurgeDelisted.class);

    /** 各库需要清理的表（有 code 列的）。 */
    private static final Map<String, List<String>> TABLES = new LinkedHashMap<>();

    static {
        TABLES.put(StoragePaths.DB_QUOTE, List.of("bars", "adj_factor", "daily_universe"));
        // 四库布局：原 fundamental/event/snapshot 的表都在 reference.db；
        // 合并成一个 key（否则三次 put 会互相覆盖，静默漏删两张表）。
        TABLES.put(StoragePaths.DB_REFERENCE, List.of(
            "fin_data", "news", "announcements", "valuation", "margin", "fundflow",
            "consensus", "sector_snapshot"));
        TABLES.put(StoragePaths.DB_FACTOR, List.of(
            "precomputed_factors", "precomputed_factors_v2",
            "tech_indicators", "tech_indicators_v2"));
    }

    private final PublicDatabases dbs;

    public PurgeDelisted(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    /**
     * @return 被清理的 code → 最后交易日
     */
    public Map<String, LocalDate> cleanup(int staleDays, boolean dryRun, boolean keepRoster) {
        var cutoff = MarketTime.today().minusDays(staleDays);
        var victims = findStale(cutoff);
        LOG.info("[purge] 判定阈值 {}（{} 天未交易），命中 {} 只", cutoff, staleDays, victims.size());
        if (victims.isEmpty()) return victims;

        var codes = new ArrayList<>(victims.keySet());
        long totalDeleted = 0;
        for (var e : TABLES.entrySet()) {
            String dbName = e.getKey();
            for (String table : e.getValue()) {
                try {
                    long n = dryRun ? countRows(dbName, table, codes)
                        : deleteRows(dbName, table, codes);
                    if (n > 0) {
                        totalDeleted += n;
                        LOG.info("[purge] {} {}{} 删除 {} 行", dbName,
                            dryRun ? "(dry-run) " : "", table, n);
                    }
                } catch (RuntimeException ex) {
                    // 表可能不存在（某个库刚建）—— 说明白，不静默
                    LOG.warn("[purge] {}.{} 跳过: {}", dbName, table, ex.getMessage());
                }
            }
        }
        if (!dryRun && !keepRoster) removeFromRoster(codes);
        LOG.info("[purge] {}共处理 {} 只，删除 {} 行", dryRun ? "[dry-run] " : "",
            victims.size(), totalDeleted);
        return victims;
    }

    /** 找"最后一根日线早于 cutoff"的个股（指数不参与）。 */
    public Map<String, LocalDate> findStale(LocalDate cutoff) {
        var out = new LinkedHashMap<String, LocalDate>();
        var rows = dbs.db(StoragePaths.DB_QUOTE).query(
                "SELECT code, MAX(d) AS md FROM bars WHERE is_index = 0 GROUP BY code")
            .list(com.jujin.freeway.db.Row.class);
        for (var r : rows) {
            long d = r.asLong("md");
            if (d <= 0) continue;
            var last = LocalDate.ofEpochDay(d);
            if (last.isBefore(cutoff)) out.put(r.asString("code"), last);
        }
        return out;
    }

    private long countRows(String dbName, String table, List<String> codes) {
        long total = 0;
        for (var batch : partition(codes, 500)) {
            var q = dbs.db(dbName).query("SELECT COUNT(*) AS n FROM " + table
                + " WHERE code IN (" + placeholders(batch.size()) + ")");
            for (int i = 0; i < batch.size(); i++) q.bind("c" + i, batch.get(i));
            total += q.one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asLong("n")).orElse(0L);
        }
        return total;
    }

    private long deleteRows(String dbName, String table, List<String> codes) {
        long total = 0;
        for (var batch : partition(codes, 500)) {
            var q = dbs.db(dbName).query("DELETE FROM " + table
                + " WHERE code IN (" + placeholders(batch.size()) + ")");
            for (int i = 0; i < batch.size(); i++) q.bind("c" + i, batch.get(i));
            var res = q.execute();
            if (res != null) total += res.rows();
        }
        return total;
    }

    /** 名录里移除，避免下次全量采集重新拉回来（先备份）。 */
    private void removeFromRoster(List<String> codes) {
        Path roster = StoragePaths.dataPath(StoragePaths.MARKET_STOCKS);
        if (!Files.exists(roster)) return;
        try {
            var drop = new java.util.HashSet<>(codes);
            var lines = Files.readAllLines(roster);
            var kept = new ArrayList<String>(lines.size());
            int removed = 0;
            for (String line : lines) {
                String code = extractCode(line);
                if (code != null && drop.contains(code)) {
                    removed++;
                    continue;
                }
                kept.add(line);
            }
            Files.copy(roster, roster.resolveSibling(roster.getFileName() + ".bak"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.write(roster, kept);
            LOG.info("[purge] 名录移除 {} 只（原 {}，剩 {}），备份 {}", removed,
                lines.size(), kept.size(), roster.getFileName() + ".bak");
        } catch (Exception e) {
            LOG.warn("[purge] 名录更新失败: {}", e.getMessage());
        }
    }

    private static String extractCode(String json) {
        int i = json.indexOf("\"code\"");
        if (i < 0) return null;
        int q1 = json.indexOf('"', i + 6);
        int q2 = q1 > 0 ? json.indexOf('"', q1 + 1) : -1;
        return q1 > 0 && q2 > q1 ? json.substring(q1 + 1, q2) : null;
    }

    private static List<List<String>> partition(List<String> all, int size) {
        var out = new ArrayList<List<String>>();
        for (int i = 0; i < all.size(); i += size) {
            out.add(all.subList(i, Math.min(all.size(), i + size)));
        }
        return out;
    }

    /** 命名占位符（freeway 的 Query 只支持命名参数，没有位置参数）。 */
    private static String placeholders(int n) {
        var sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(":c").append(i);
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        int days = 180;
        boolean dryRun = false, keepRoster = false, vacuum = false;
        for (String a : args) {
            if (a.startsWith("--days=")) days = Integer.parseInt(a.substring(7));
            else if ("--dry-run".equals(a)) dryRun = true;
            else if ("--keep-roster".equals(a)) keepRoster = true;
            else if ("--vacuum".equals(a)) vacuum = true;
            else {
                System.out.println("用法: PurgeDelisted [--days=180] [--dry-run] [--keep-roster] [--vacuum]");
                return;
            }
        }
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String n) { return null; }
            @Override public String resolve(String n, String d) { return d; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> s) {
                return s.defaultValue();
            }
            @Override public String expand(String i) { return i; }
        };
        var dbs = new PublicDatabases(symbols, StoragePaths.data());
        dbs.bootstrapAll();
        var purge = new PurgeDelisted(dbs);
        var before = sizeOf();
        var victims = purge.cleanup(days, dryRun, keepRoster);
        if (!dryRun && !victims.isEmpty()) {
            System.out.println("\n样本（最多 10 只）：");
            victims.entrySet().stream().limit(10)
                .forEach(e -> System.out.println("  " + e.getKey() + " 最后交易 " + e.getValue()));
            if (vacuum) {
                for (var dbName : TABLES.keySet()) {
                    long t0 = System.currentTimeMillis();
                    dbs.db(dbName).query("VACUUM").execute();
                    System.out.printf("  VACUUM %s 完成（%.1fs）%n", dbName,
                        (System.currentTimeMillis() - t0) / 1000.0);
                }
            }
            System.out.println("\n体积：" + before + " → " + sizeOf());
        }
    }

    private static String sizeOf() {
        long total = 0;
        for (var dbName : TABLES.keySet()) {
            try {
                total += Files.size(StoragePaths.dataPath(dbName));
            } catch (Exception ignored) { }
        }
        return String.format("%.1f GB", total / 1073741824.0);
    }
}
