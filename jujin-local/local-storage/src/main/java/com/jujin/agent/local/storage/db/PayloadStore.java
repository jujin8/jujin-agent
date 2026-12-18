package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.EventCoveragePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * `(code, as_of, payload)` 形态的快照/事件表读写 —— 六个 JSONL 缓存的统一落点。
 *
 * <h2>为什么用 payload 而不拆列</h2>
 * 这些缓存原本就是"一行 JSON"（`{date,title,text}` / `{pe,pb,...}`），读取侧自己解析。
 * 拆成 40 个列要**猜每个上游字段**，猜错就是静默空值；而"一行 JSON + 主键去重"
 * 保留了原有语义，只是把"追加到文件"换成"upsert 到表"。
 *
 * <h2>换来什么</h2>
 * <ul>
 *   <li>**主键去重**：同一个 (code, date) 重复写不会堆行（旧 JSONL 追加会）</li>
 *   <li>**按日期范围查**：不再扫整个文件</li>
 *   <li>**保留期清理**：`purgeBefore` 一条 DELETE，不用滚动归档文件</li>
 *   <li>**没有 5.5 万个文件**：备份/迁移/校验的基数从 5 万降到 5</li>
 * </ul>
 *
 * <p>表名走白名单：这些表名要拼进 SQL，不允许外部传入任意字符串。
 */
public final class PayloadStore implements EventCoveragePort {

    private static final Logger LOG = LoggerFactory.getLogger(PayloadStore.class);

    /** 允许的表（白名单，防拼接注入；新增表必须先登记）。 */
    private static final Set<String> TABLES = Set.of(
        "news", "announcements",            // event.db
        "valuation", "margin", "fundflow", "consensus");  // snapshot.db

    private final PublicDatabases dbs;
    private final java.util.concurrent.atomic.AtomicLong writeVersion =
        new java.util.concurrent.atomic.AtomicLong();

    @Inject
    public PayloadStore(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    private Database db(String table) {
        requireTable(table);
        return dbs.db(switch (table) {
            case "news", "announcements" -> StoragePaths.DB_REFERENCE;
            default -> StoragePaths.DB_REFERENCE;
        });
    }

    private static void requireTable(String table) {
        if (!TABLES.contains(table)) {
            throw new IllegalArgumentException("未登记的表: " + table);
        }
    }

    /**
     * 单行 upsert（幂等）。
     *
     * <p>两组表的键不同：
     * <ul>
     *   <li>快照表（valuation/margin/fundflow/consensus）：`(code, as_of)` —— 一天一条</li>
     *   <li>事件表（news/announcements）：`(code, as_of, id)` —— 一天可能多条，
     *       `id = sha1(payload)`，同一条重复采才去重</li>
     * </ul>
     */
    public void upsert(String table, String code, LocalDate asOf, String payload) {
        requireTable(table);          // **先校验再 try**：白名单是编程错误，不能被数据错一起吞掉
        if (payload == null || payload.isBlank()) return;
        boolean multi = isMultiRowTable(table);
        try {
            if (multi) {
                db(table).query("INSERT INTO " + table + " (code, as_of, id, payload) "
                        + "VALUES (:code, :as_of, :id, :payload) "
                        + "ON CONFLICT (code, as_of, id) DO UPDATE SET payload = excluded.payload")
                    .bind("code", code)
                    .bind("as_of", asOf.toString())
                    .bind("id", digest(payload))
                    .bind("payload", payload)
                    .execute();
            } else {
                db(table).query("INSERT INTO " + table + " (code, as_of, payload) "
                        + "VALUES (:code, :as_of, :payload) "
                        + "ON CONFLICT (code, as_of) DO UPDATE SET payload = excluded.payload")
                    .bind("code", code)
                    .bind("as_of", asOf.toString())
                    .bind("payload", payload)
                    .execute();
            }
            writeVersion.incrementAndGet();
        } catch (RuntimeException e) {
            LOG.warn("[payload] 写入 {} {}@{} 失败: {}", table, code, asOf, e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(table + ":" + code + "@" + asOf,
                "写入 " + table + " 失败", e);
        }
    }

    /** 一天可多条的表格（主键带 id）。 */
    private static boolean isMultiRowTable(String table) {
        return "news".equals(table) || "announcements".equals(table);
    }

    /** 内容摘要 —— 同一条新闻重复采才会撞键。 */
    static String digest(String payload) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] h = md.digest(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    /**
     * 批量 upsert 多行事件表（news/announcements）—— 一条多行 INSERT，避免每条新闻一次提交。
     *
     * <p>单条 {@link #upsert} 在新闻回填里是瓶颈：一只票 10 条新闻 = 10 次 SQLite 提交，
     * 5000 只就是 5 万次。这里按主键 id 去重，一条语句写入一批。
     */
    public void upsertBatch(String table, String code, LocalDate asOf, List<String> payloads) {
        requireTable(table);
        if (payloads == null || payloads.isEmpty()) return;
        if (!isMultiRowTable(table)) {
            for (String p : payloads) upsert(table, code, asOf, p);
            return;
        }
        final int CHUNK = 80;
        try {
            for (int start = 0; start < payloads.size(); start += CHUNK) {
                int end = Math.min(payloads.size(), start + CHUNK);
                var sql = new StringBuilder("INSERT INTO " + table
                    + " (code, as_of, id, payload) VALUES ");
                for (int i = start; i < end; i++) {
                    if (i > start) sql.append(',');
                    int k = i - start;
                    sql.append("(:code, :a, :id").append(k).append(", :p").append(k).append(')');
                }
                sql.append(" ON CONFLICT (code, as_of, id) DO UPDATE SET payload = excluded.payload");
                var q = db(table).query(sql.toString()).bind("code", code)
                    .bind("a", asOf.toString());
                for (int i = start; i < end; i++) {
                    String payload = payloads.get(i);
                    int k = i - start;
                    q = q.bind("id" + k, digest(payload)).bind("p" + k, payload);
                }
                q.execute();
            }
            writeVersion.incrementAndGet();
        } catch (RuntimeException e) {
            LOG.warn("[payload] 批量写入 {} {}@{} 失败: {}", table, code, asOf, e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(table + ":" + code,
                "批量写入 " + table + " 失败", e);
        }
    }

    /** 取 `as_of <= asOf` 的行（按日期升序），保持与旧 JSONL 读取一致的顺序。 */
    public List<Row> queryAsOf(String table, String code, LocalDate asOf) {
        requireTable(table);
        try {
            return db(table).query("SELECT as_of, payload FROM " + table
                    + " WHERE code = :code AND as_of <= :as_of ORDER BY as_of")
                .bind("code", code).bind("as_of", asOf.toString())
                .list(com.jujin.freeway.db.Row.class).stream()
                .map(r -> new Row(LocalDate.parse(r.asString("as_of")), r.asString("payload")))
                .toList();
        } catch (RuntimeException e) {
            // 读失败 ≠ 这只票没有该类数据（后者会让下游把"没采到"当成"本来就没有"）
            LOG.warn("[payload] 读取 {} {}@{}: {}", table, code, asOf, e.getMessage());
            throw new DataReadException(table + ":" + code + "@" + asOf, "读取 " + table + " 失败", e);
        }
    }

    /** 取全部行（升序）。 */
    public List<Row> all(String table, String code) {
        requireTable(table);
        try {
            return db(table).query("SELECT as_of, payload FROM " + table
                    + " WHERE code = :code ORDER BY as_of")
                .bind("code", code)
                .list(com.jujin.freeway.db.Row.class).stream()
                .map(r -> new Row(LocalDate.parse(r.asString("as_of")), r.asString("payload")))
                .toList();
        } catch (RuntimeException e) {
            LOG.warn("[payload] 读取 {} {}", table, code, e.getMessage());
            throw new DataReadException(table + ":" + code, "读取 " + table + " 失败", e);
        }
    }

    public Optional<LocalDate> latest(String table, String code) {
        return oneDate(table, code, "MAX");
    }

    public Optional<LocalDate> earliest(String table, String code) {
        return oneDate(table, code, "MIN");
    }

    private Optional<LocalDate> oneDate(String table, String code, String agg) {
        try {
            return db(table).query("SELECT " + agg + "(as_of) AS d FROM " + table
                    + " WHERE code = :code")
                .bind("code", code)
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("d"))
                .filter(v -> v != null && !v.isBlank())
                .map(LocalDate::parse);
        } catch (RuntimeException e) {
            LOG.warn("[payload] 读取 {} {} 日期边界: {}", table, code, e.getMessage());
            throw new DataReadException(table + ":" + code, "读取 " + table + " 日期边界失败", e);
        }
    }

    /**
     * 某日全市场 payload（code → payload）—— 横截面聚合用。
     *
     * <p>与逐股 {@link #queryAsOf} 的区别：一次查出当天所有股票，避免 5000 次点查。
     * 表无该日数据时返回空 map（不是异常）。
     */
    public Map<String, String> payloadsAt(String table, LocalDate asOf) {
        requireTable(table);
        try {
            var out = new java.util.LinkedHashMap<String, String>();
            for (var r : db(table).query("SELECT code, payload FROM " + table
                    + " WHERE as_of = :as_of")
                .bind("as_of", asOf.toString())
                .list(com.jujin.freeway.db.Row.class)) {
                out.put(r.asString("code"), r.asString("payload"));
            }
            return out;
        } catch (RuntimeException e) {
            LOG.warn("[payload] 读取 {} @{} 失败: {}", table, asOf, e.getMessage());
            throw new DataReadException(table + "@" + asOf, "读取 " + table + " 失败", e);
        }
    }

    /** 表级覆盖度（行数/股票数/日期范围）—— 事件数据是否已铺到全市场。 */
    @Override
    public EventCoveragePort.Coverage coverage(String table) {
        requireTable(table);
        try {
            var row = db(table).query("SELECT COUNT(*) AS n, COUNT(DISTINCT code) AS c, "
                    + "MIN(as_of) AS mn, MAX(as_of) AS mx FROM " + table)
                .one(com.jujin.freeway.db.Row.class).orElse(null);
            if (row == null) return new EventCoveragePort.Coverage(0, 0, null, null);
            String mn = row.asString("mn");
            String mx = row.asString("mx");
            Long n = row.asLong("n");
            Long c = row.asLong("c");
            return new EventCoveragePort.Coverage(n == null ? 0 : n, c == null ? 0 : c.intValue(),
                mn == null || mn.isBlank() ? null : LocalDate.parse(mn),
                mx == null || mx.isBlank() ? null : LocalDate.parse(mx));
        } catch (RuntimeException e) {
            LOG.warn("[payload] 统计 {} 覆盖度失败: {}", table, e.getMessage());
            throw new DataReadException(table, "统计 " + table + " 覆盖度失败", e);
        }
    }

    /** 不晚于 {@code asOf} 的最近一个有数据的日期。 */
    public Optional<LocalDate> latestAsOfOnOrBefore(String table, LocalDate asOf) {
        requireTable(table);
        try {
            return db(table).query("SELECT MAX(as_of) AS d FROM " + table
                    + " WHERE as_of <= :as_of")
                .bind("as_of", asOf.toString())
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("d"))
                .filter(v -> v != null && !v.isBlank())
                .map(LocalDate::parse);
        } catch (RuntimeException e) {
            LOG.warn("[payload] 读取 {} 最近日期失败: {}", table, e.getMessage());
            throw new DataReadException(table, "读取 " + table + " 最近日期失败", e);
        }
    }

    /** 保留期清理：删掉 `asOf` 之前的行，返回删除条数。 */
    public int purgeBefore(String table, LocalDate cutoff) {
        requireTable(table);
        try {
            var res = db(table).query("DELETE FROM " + table + " WHERE as_of < :cutoff")
                .bind("cutoff", cutoff.toString()).execute();
            int n = res == null ? 0 : res.rows();
            if (n > 0) {
                writeVersion.incrementAndGet();
                LOG.info("[payload] {} 清理 {} 行（早于 {}）", table, n, cutoff);
            }
            return n;
        } catch (RuntimeException e) {
            LOG.warn("[payload] 清理 {} 失败: {}", table, e.getMessage());
            return 0;
        }
    }

    /** 进程内数据写入代数：缓存方纳入 key，避免采集写半途被永久缓存。 */
    public long writeVersion() {
        return writeVersion.get();
    }

    /** 从原始 JSON 行里取 `"date":"..."`（写入时用它做主键日期，避免调用方再传一遍）。 */
    public static LocalDate dateOf(String jsonLine) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("\"date\"\\s*:\\s*\"([0-9]{4}-[0-9]{2}-[0-9]{2})\"")
            .matcher(jsonLine);
        return m.find() ? LocalDate.parse(m.group(1)) : MarketTime.today();
    }

    /** 便捷：按行批量 upsert（日期取自各行 JSON）。 */
    public void appendLines(String table, String code, String multiLine) {
        for (String line : multiLine.split("\\n")) {
            if (line.isBlank()) continue;
            upsert(table, code, dateOf(line), line);
        }
    }

    /** 一行（日期 + 原始 JSON）。 */
    public record Row(LocalDate asOf, String payload) {}
}
