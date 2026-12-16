package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.model.SectorEntry;

/**
 * Date-keyed sector/industry performance cache for trend analysis.
 *
 * <p>Stores daily snapshots of sector performance (change %, stock count, leaders)
 * enabling heat and continuity analysis across time.
 *
 * <p>Files: {@code ~/.jujin-agent/market/sectors/{source}_{type}.jsonl}
 * <br>Examples:
 * <ul>
 *   <li>{@code market/sectors/eastmoney_concept.jsonl} — East Money concept blocks</li>
 *   <li>{@code market/sectors/eastmoney_industry.jsonl} — East Money industry ranking</li>
 *   <li>{@code market/sectors/fuyao_concept.jsonl} — 同花顺 concept tags</li>
 * </ul>
 *
 * <p>Each line: {"date":"2026-07-05","snapshot":[{"name":"...","changePct":2.5,...}]}
 */
public final class SectorCache implements com.jujin.agent.storage.port.SectorPort,
    com.jujin.agent.storage.port.SectorWritePort {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCache.class);

    /**
     * 落 `snapshot.db.sector_snapshot`（2026-11-06 起；原 `market/sectors/*.jsonl` 已退役）。
     *
     * <p>**为什么与板块热度同库**：热度是从快照派生的，同库之后"先算热度后采快照"
     * 这种顺序错误会立刻暴露（热度有值而快照为空），而不是跨存储静默空值。
     */
    private final PublicDatabases dbs;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCache(PublicDatabases dbs) {
        this.dbs = dbs;
    }


    /**
     * Append a daily snapshot of sector performance.
     *
     * @param source   e.g. "eastmoney", "fuyao"
     * @param type     e.g. "concept", "industry"
     * @param date     snapshot date
     * @param sectors  sector performance entries
     */
    public void append(String source, String type, LocalDate date, List<SectorEntry> sectors) {
        if (sectors == null || sectors.isEmpty()) return;
        try {
            var db = dbs.db(StoragePaths.DB_REFERENCE);
            com.jujin.agent.storage.port.WriteGate.shared().write(() -> db.transaction(() -> {
                for (var e : sectors) {
                    db.query("INSERT INTO sector_snapshot "
                            + "(source, type, as_of, name, change_pct, stock_count, leader) "
                            + "VALUES (:s, :t, :d, :n, :c, :k, :l) "
                            + "ON CONFLICT (source, type, as_of, name) DO UPDATE SET "
                            + "change_pct = excluded.change_pct, stock_count = excluded.stock_count, "
                            + "leader = excluded.leader")
                        .bind("s", source).bind("t", type).bind("d", date.toString())
                        .bind("n", e.name()).bind("c", e.changePct())
                        .bind("k", e.stockCount()).bind("l", e.leader())
                        .execute();
                }
            }));
            return;                       // 已入库，不再走文件追加
        } catch (RuntimeException ex) {
            LOG.warn("SectorCache 写库失败 {}/{}@{}: {}", source, type, date, ex.getMessage());
            // 写失败 ≠ 写了 0 条：不能把磁盘/库故障伪装成“采集成功、只是没数据”。
            throw new com.jujin.agent.storage.DataWriteException(
                "sector_snapshot:" + source + "/" + type, "写入板块快照失败", ex);
        }
    }

    /**
     * Query sector snapshots within a date range, chronological (oldest first).
     *
     * @param source  e.g. "eastmoney"
     * @param type    e.g. "concept", "industry"
     * @param from    start date (inclusive), null for earliest
     * @param to      end date (inclusive), null for latest
     * @return list of date → sectors entries
     */
    public List<SectorDay> query(String source, String type, LocalDate from, LocalDate to) {
        // 进程级文件解析缓存：同文件同版本只解析一次（预计算 5534×N 天重复查询时收益显著）
        var all = queryAllCached(source, type);
        if (all.isEmpty()) return all;
        var results = new ArrayList<SectorDay>();
        for (var day : all) {
            LocalDate d = day.date();
            if ((from != null && d.isBefore(from)) || (to != null && d.isAfter(to))) continue;
            results.add(day);
        }
        return results;  // all 已按日期升序，过滤保持顺序
    }

    /** 文件解析缓存: path → (size, mtime, 全量行)。文件更新（size/mtime 变化）自动失效。 */

    /**
     * 全量读（日期升序，遵循 {@link com.jujin.agent.storage.port.SectorPort} 契约）。
     *
     * <p>不再有"文件解析缓存"：库本身带索引，`(source,type)` 一天一行，
     * 旧实现缓解的是"重复解析 jsonl"的问题，换库后这个成本不存在。
     */
    private List<SectorDay> queryAllCached(String source, String type) {
        try {
            var rows = dbs.db(StoragePaths.DB_REFERENCE)
                .query("SELECT as_of, name, change_pct, stock_count, leader FROM sector_snapshot "
                    + "WHERE source = :s AND type = :t ORDER BY as_of ASC")
                .bind("s", source).bind("t", type)
                .list(com.jujin.freeway.db.Row.class);
            var byDay = new LinkedHashMap<LocalDate, List<SectorEntry>>();
            for (var r : rows) {
                LocalDate d = LocalDate.parse(r.asString("as_of"));
                byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(new SectorEntry(
                    r.asString("name"),
                    r.asBigDecimal("change_pct") == null ? 0 : r.asBigDecimal("change_pct").doubleValue(),
                    r.asInt("stock_count") == null ? 0 : r.asInt("stock_count"),
                    r.asString("leader")));
            }
            var out = new ArrayList<SectorDay>(byDay.size());
            byDay.forEach((d, list) -> out.add(new SectorDay(d, list)));
            return out;
        } catch (RuntimeException e) {
            // 读失败 ≠ 该板块类型没有数据（会让"板块缺失"被当成事实参与判断）
            LOG.warn("SectorCache 读库失败 {}/{}: {}", source, type, e.getMessage());
            throw new DataReadException("sector_snapshot:" + source + "/" + type,
                "读取板块快照失败", e);
        }
    }

    /** 出现过的 (source, type) 组合（供逐对取最新快照）。 */
    public List<String[]> distinctSources() {
        try {
            return dbs.db(StoragePaths.DB_REFERENCE)
                .query("SELECT DISTINCT source, type FROM sector_snapshot ORDER BY source, type")
                .list(com.jujin.freeway.db.Row.class).stream()
                .map(r -> new String[]{r.asString("source"), r.asString("type")})
                .toList();
        } catch (RuntimeException e) {
            LOG.warn("SectorCache 读 source/type 组合失败: {}", e.getMessage());
            throw new DataReadException("sector_snapshot", "读取板块来源列表失败", e);
        }
    }

    /** 数据签名（供因子依赖指纹）：行数 + 最新日期，库变更即刻反映；无数据返回空串。 */
    public String signature() {
        try {
            var r = dbs.db(StoragePaths.DB_REFERENCE)
                .query("SELECT COUNT(*) AS n, MAX(as_of) AS d FROM sector_snapshot")
                .one(com.jujin.freeway.db.Row.class).orElse(null);
            if (r == null) return "";
            long n = r.asLong("n") == null ? 0 : r.asLong("n");
            String d = r.asString("d");
            return n <= 0 || d == null || d.isBlank() ? "" : n + "@" + d;
        } catch (RuntimeException e) {
            // 签名读不出来必须拒绝比较：返回 "" 等于宣称"数据没变"
            LOG.warn("SectorCache 读签名失败: {}", e.getMessage());
            throw new DataReadException("sector_snapshot", "读取板块数据签名失败", e);
        }
    }

    /** 最新快照日期（聚合查询）。 */
    public Optional<LocalDate> latestDate(String source, String type) {
        try {
            return dbs.db(StoragePaths.DB_REFERENCE)
                .query("SELECT MAX(as_of) AS d FROM sector_snapshot WHERE source = :s AND type = :t")
                .bind("s", source).bind("t", type)
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("d"))
                .filter(v -> v != null && !v.isBlank())
                .map(LocalDate::parse);
        } catch (RuntimeException e) {
            LOG.warn("SectorCache 读最新日期失败 {}/{}: {}", source, type, e.getMessage());
            throw new DataReadException("sector_snapshot:" + source + "/" + type,
                "读取板块最新日期失败", e);
        }
    }

    // 统一走 DataUtils.escapeJson（旧手写版漏转 \t\b\f\控制符；NewsCache/ConsensusCache/
    // AnnouncementsCache 已收敛，本处补齐）。
    private static String escape(String s) {
        return com.jujin.agent.config.DataUtils.escapeJson(s);
    }

    // ── Convenience formatter for LLM/API consumption ──────────


}
