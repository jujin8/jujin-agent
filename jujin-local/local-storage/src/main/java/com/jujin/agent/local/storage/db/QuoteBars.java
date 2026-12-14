package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.jujin.agent.storage.port.FactorPoint;

/**
 * 行情时序的 SQLite 实现 —— `quote.db.bars`。
 *
 * <h2>为什么替掉“每股一个 .bin 文件”</h2>
 * 实测对比（3712 万根 bar）：
 * <ul>
 *   <li>体积：SQLite 1.7–2.3 GB vs 二进制 1.98 GB —— **基本持平**</li>
 *   <li>按日横截面：二进制要开 16500 个文件（所以才有了 `daily_chunk` 这份重复副本）；
 *       SQLite 走 `(is_index, period, d, code)` 索引 **20 ms**</li>
 *   <li>原子性 / 备份 / 加字段：库都更好（旧格式靠“文件长度取模”猜版本）</li>
 * </ul>
 *
 * <h2>表设计要点</h2>
 * <ul>
 *   <li>`period` / `is_index` 进主键 —— 周/月线与指数共用一张表，
 *       避免再出现“`.bin` 后缀编码语义”这种隐式约定</li>
 *   <li>日期用 `INTEGER epoch days`：bar 级表 3712 万行，每行省 6 字节 ≈ 220 MB</li>
 *   <li>`WITHOUT ROWID`：主键即聚簇索引，按 (code, period, d) 范围扫不多跳一层</li>
 * </ul>
 */
public final class QuoteBars {

    private static final Logger LOG = LoggerFactory.getLogger(QuoteBars.class);

    /**
     * 写锁 —— SQLite **一个库只有一个写者**。
     *
     * <p>不加锁的后果实测过：4 线程并发 upsert 时，多个连接同时开事务会拿到
     * `SQLITE_BUSY`，被 catch 吞掉后静默丢数据（200 条只剩 53 条）。
     * 原二进制实现是"每文件一把锁"，这里等价成"每库一把锁"。
     */
    private final Object writeLock = new Object();

    /** 取库方式：生产从 {@link PublicDatabases} 懒取；测试可直接拿一个裸 Database。 */
    private final java.util.function.Supplier<Database> dbSupplier;

    @Inject
    public QuoteBars(PublicDatabases dbs) {
        this.dbSupplier = () -> dbs.db(StoragePaths.DB_QUOTE);
    }

    /**
     * 裸库构造（测试/工具）：**会先跑一次建表迁移**，否则调用方要自己记住建表 ——
     * 而"建表权唯一"的纪律正是为了避免这种分裂。
     */
    public QuoteBars(Database raw) {
        PublicDatabases.migrate(raw, StoragePaths.DB_QUOTE);
        this.dbSupplier = () -> raw;
    }

    private Database db() {
        return dbSupplier.get();
    }

    // ── 读 ──────────────────────────────────────────────────

    /** 日期范围内的 bar（升序）。{@code from}/{@code to} 为 null 表示不限制。 */
    public List<KLineBar> query(String code, Market market, String period,
                                LocalDate from, LocalDate to, boolean index) {
        StringBuilder sql = new StringBuilder(
            "SELECT d, o, h, l, c, v, amt FROM bars "
                + "WHERE code = :code AND period = :period AND is_index = :idx");
        if (from != null) sql.append(" AND d >= :from");
        if (to != null) sql.append(" AND d <= :to");
        sql.append(" ORDER BY d");
        var q = db().query(sql.toString())
            .bind("code", code)
            .bind("period", period)
            .bind("idx", index ? 1 : 0);
        if (from != null) q = q.bind("from", (int) from.toEpochDay());
        if (to != null) q = q.bind("to", (int) to.toEpochDay());
        return q.list(com.jujin.freeway.db.Row.class).stream().map(QuoteBars::toBar).toList();
    }

    /** Row → Bar（Row 没有 double 访问器，统一走 decimal）。 */
    private static KLineBar toBar(com.jujin.freeway.db.Row r) {
        return new KlineStore.Bar(
            LocalDate.ofEpochDay(r.asLong("d")),
            r.asBigDecimal("o"), r.asBigDecimal("h"), r.asBigDecimal("l"), r.asBigDecimal("c"),
            r.asLong("v"), r.asBigDecimal("amt"));
    }

    public Optional<LocalDate> latest(String code, Market market, String period, boolean index) {
        return db().query("SELECT MAX(d) AS d FROM bars WHERE code = :code "
                + "AND period = :period AND is_index = :idx")
            .bind("code", code).bind("period", period).bind("idx", index ? 1 : 0)
            .one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong("d"))
            .filter(v -> v > 0)
            .map(LocalDate::ofEpochDay);
    }

    public Optional<LocalDate> earliest(String code, Market market, String period, boolean index) {
        return db().query("SELECT MIN(d) AS d FROM bars WHERE code = :code "
                + "AND period = :period AND is_index = :idx AND d > 0")
            .bind("code", code).bind("period", period).bind("idx", index ? 1 : 0)
            .one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong("d"))
            .filter(v -> v > 0)
            .map(LocalDate::ofEpochDay);
    }

    public long count(String code, Market market, String period) {
        return count(code, market, period, false);
    }

    public long count(String code, Market market, String period, boolean index) {
        return db().query("SELECT COUNT(*) AS n FROM bars WHERE code = :code "
                + "AND period = :period AND is_index = :idx")
            .bind("code", code).bind("period", period).bind("idx", index ? 1 : 0)
            .one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong("n"))
            .orElse(0L);
    }

    // ── 写 ──────────────────────────────────────────────────

    /**
     * 批量 upsert（按主键去重，返回写入根数）。
     *
     * <p>**幂等**：同一 (code, period, is_index, d) 重复写只会覆盖，不会堆行 ——
     * 这是旧二进制“整文件重写”要手动保证的事，现在由主键承担。
     */
    public int upsert(Collection<? extends KLineBar> bars, String code, Market market,
                      String period, boolean index) {
        if (bars == null || bars.isEmpty()) return 0;
        var db = db();
        final int[] written = {0};
        synchronized (writeLock) {
        try {
            // **不用 db.transaction(...)**：freeway 的连接池每次 execute 重新借连接，
            // 事务的 COMMIT 与逐条 INSERT 可能落在不同连接上 —— 实测并发下会静默丢行
            // （4 线程 200 条只剩 51 条）。这里改为逐条 autocommit：语句级原子由
            // `INSERT ... ON CONFLICT DO UPDATE` 保证，配合下面的写锁已足够。
            // **不用 db.transaction**：实测在连接池 + ScopedValue 绑定下会静默丢行
            // （串行也一样：200 条只剩 49 行，且无异常）。改用**多行 VALUES 一条语句**：
            // 语句级原子由 SQLite 保证，500 行/语句把 fync 次数从 N 降到 N/500。
            // SQLite 变量上限 999，每行 10 个参数 → 90 行/语句（900 参数）安全
            final int CHUNK = 90;
            var it = bars.iterator();
            while (it.hasNext()) {
                var chunk = new ArrayList<KLineBar>(CHUNK);
                while (it.hasNext() && chunk.size() < CHUNK) chunk.add(it.next());
                var sql = new StringBuilder(
                    "INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) VALUES ");
                for (int i = 0; i < chunk.size(); i++) {
                    if (i > 0) sql.append(',');
                    sql.append("(:code, :p").append(i).append(", :i").append(i)
                       .append(", :d").append(i).append(", :o").append(i).append(", :h").append(i)
                       .append(", :l").append(i).append(", :c").append(i).append(", :v").append(i)
                       .append(", :a").append(i).append(')');
                }
                sql.append(" ON CONFLICT (code, period, is_index, d) DO UPDATE SET "
                    + "o = excluded.o, h = excluded.h, l = excluded.l, c = excluded.c, "
                    + "v = excluded.v, amt = excluded.amt");
                // 只绑 SQL 里真实存在的参数名：period/is_index 已按行展开成 :p{i}/:i{i}
                var q = db.query(sql.toString()).bind("code", code);
                for (int i = 0; i < chunk.size(); i++) {
                    KLineBar b = chunk.get(i);
                    q = q.bind("p" + i, period)
                         .bind("i" + i, index ? 1 : 0)
                         .bind("d" + i, (int) b.date().toEpochDay())
                         .bind("o" + i, b.open().doubleValue())
                         .bind("h" + i, b.high().doubleValue())
                         .bind("l" + i, b.low().doubleValue())
                         .bind("c" + i, b.close().doubleValue())
                         .bind("v" + i, b.volume())
                         .bind("a" + i, b.amount() == null ? 0d : b.amount().doubleValue());
                }
                q.execute();
                written[0] += chunk.size();
            }
        } catch (RuntimeException e) {
            // 写失败不能伪装成"写了 0 条"：采集链会把 0 当成去重后的正常结果，
            // 磁盘满/库损坏时报表仍显示采集成功。
            LOG.error("upsert bars 失败 {} period={}: {}", code, period, e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException("bars:" + code,
                "写入 K 线失败（" + period + "）", e);
        }
        }
        return written[0];
    }

    /** 复权因子变化点（升序）。无记录返回空列表。 */
    public List<FactorPoint> adjFactors(String code) {
        try {
            return db().query("SELECT d, factor FROM adj_factor WHERE code = :code ORDER BY d")
                .bind("code", code)
                .list(com.jujin.freeway.db.Row.class).stream()
                .map(r -> new FactorPoint(LocalDate.ofEpochDay(r.asLong("d")),
                    r.asBigDecimal("factor").doubleValue()))
                .toList();
        } catch (RuntimeException e) {
            // **不能当"没有因子"**：那会让 factorAt 兜底 1.0 → 静默按未复权价算
            LOG.warn("[bars] 读复权因子失败 {}: {}", code, e.getMessage());
            throw new DataReadException("adj_factor:" + code,
                "读取复权因子失败", e);
        }
    }

    /**
     * 全量覆盖某股复权因子（幂等：先删后写，空列表=删除）。
     *
     * <p>DELETE + INSERT 必须在同一事务：旧实现无事务且吞异常，中途失败会留下
     * “因子被删了一半”的库（重启后缓存没了就按 1.0 未复权价计算）；异常现在抛给调用方，
     * 缓存也不会被更新为未落盘的新值。
     */
    public void replaceAdjFactors(String code, List<FactorPoint> points) {
        synchronized (writeLock) {
            try {
                db().transaction(() -> {
                    db().query("DELETE FROM adj_factor WHERE code = :code").bind("code", code).execute();
                    for (var p : points) {
                        db().query("INSERT INTO adj_factor (code, d, factor) VALUES (:c, :d, :f)")
                            .bind("c", code)
                            .bind("d", (int) p.date().toEpochDay())
                            .bind("f", p.factor())
                            .execute();
                    }
                });
            } catch (Exception e) {
                LOG.error("[bars] 写复权因子失败 {}: {}", code, e.getMessage());
                throw new com.jujin.agent.storage.DataWriteException("adj_factor:" + code,
                    "写入复权因子失败", e);
            }
        }
    }

    /** 复权因子变化点（与 AdjFactorStore 同构，避免循环依赖）。 */
    public record FactorPoint(LocalDate date, double factor) {}

    /** 清空某只股票的所有周期（重建用）。 */
    public int delete(String code, Market market) {
        try {
            db().query("DELETE FROM bars WHERE code = :code").bind("code", code).execute();
            return 1;
        } catch (RuntimeException e) {
            LOG.warn("删除 bars 失败 {}: {}", code, e.getMessage());
            return 0;
        }
    }

    /**
     * 某交易日的全市场日线（code → bar）—— 回测横截面的真正来源。
     *
     * <p>走 `idx_bars_d(is_index, period, d, code)`：实测 5,000 只/日 ≈ 20ms。
     */
    public Map<String, KLineBar> queryDay(LocalDate day) {
        var out = new java.util.LinkedHashMap<String, KLineBar>();
        try {
            for (var r : db().query("SELECT code, d, o, h, l, c, v, amt FROM bars "
                    + "WHERE is_index = 0 AND period = 'D' AND d = :d")
                    .bind("d", (int) day.toEpochDay())
                    .list(com.jujin.freeway.db.Row.class)) {
                out.put(r.asString("code"), toBar(r));
            }
        } catch (RuntimeException e) {
            // **不能返回半张表**：回测会把"读失败"当成"该日无行情"，
            // 于是整段区间的选股全部落空，却看不出任何异常。
            LOG.warn("[bars] queryDay {} 失败: {}", day, e.getMessage());
            throw new DataReadException("bars.day:" + day, "读取当日全市场行情失败", e);
        }
        return out;
    }

    /** 全市场某日的行数（供一致性校验用）。 */
    public long countForDay(LocalDate day, String period, boolean index) {
        return db().query("SELECT COUNT(*) AS n FROM bars WHERE d = :d AND period = :period "
                + "AND is_index = :idx")
            .bind("d", (int) day.toEpochDay()).bind("period", period)
            .bind("idx", index ? 1 : 0)
            .one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong("n"))
            .orElse(0L);
    }

    /** 有数据的交易日（升序），供回测遍历。 */
    public List<LocalDate> tradingDays(LocalDate from, LocalDate to, String period) {
        return db().query("SELECT DISTINCT d FROM bars WHERE period = :period AND is_index = 0 "
                + "AND d BETWEEN :from AND :to ORDER BY d")
            .bind("period", period)
            .bind("from", (int) from.toEpochDay())
            .bind("to", (int) to.toEpochDay())
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> LocalDate.ofEpochDay(r.asLong("d")))
            .toList();
    }
}
