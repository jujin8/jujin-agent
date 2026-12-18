package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.storage.port.Snapshot;

/**
 * 打板快照缓存 — 每日收盘后持久化全市场打板情绪数据。
 *
 * <p>每条 JSONL 记录对应一个交易日的打板温度计快照：
 * <pre>{@code
 * {"date":"2026-07-26","ztCount":68,"zbCount":12,"dtCount":8,
 *  "breakRate":15.0,"maxHeight":7,"ladder":{"2":15,"3":8,"4":4,"5":2,"7":1}}
 * }</pre>
 *
 * <p>用于回测时还原历史打板情绪（asOfDate &lt; today），解决实时 API 不可回放的问题。
 * 与 {@link NewsCache} / {@link SectorCache} 采用相同的 JSONL 追加模式。
 */
public final class LimitUpCache {

    private static final Logger LOG = LoggerFactory.getLogger(LimitUpCache.class);
    private static final String FILE_NAME = "limit_up_snapshot.jsonl";

    private final Path cachePath;
    private final JsonlCacheWriter writer = new JsonlCacheWriter(LimitUpCache.class);

    @Inject
    public LimitUpCache(@Inject("dataDir") Path homeDir) {
        this.cachePath = homeDir.resolve(StoragePaths.MARKET_SECTORS).resolve(FILE_NAME);
    }

    /** 单日快照 */
    public record Snapshot(LocalDate date, int ztCount, int zbCount, int dtCount,
                           double breakRate, int maxHeight, Map<Integer, Integer> ladder,
                           Map<String, Integer> industryHeat, List<String> topThemes) {
        public static Snapshot empty(LocalDate date) {
            return new Snapshot(date, 0, 0, 0, 0, 0, Map.of(), Map.of(), List.of());
        }
    }

    /** 追加当日快照（收盘后调用）。已存在当天记录则跳过去重。 */
    /** 写经队列异步落盘 — 查重必须同时看见"已入队未落盘"的日期（历史缺陷：同会话双 append 都通过）。 */
    private final java.util.Set<java.time.LocalDate> pendingDates =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    public void append(Snapshot snap) {
        if (!pendingDates.add(snap.date())) {
            return;
        }
        if (query(snap.date()).isPresent()) {
            LOG.debug("LimitUpCache: snapshot for {} already exists, skipping", snap.date());
            pendingDates.remove(snap.date());
            return;
        }
        try {
            // 成功或失败都要释放 pending：失败后允许下次重试，成功时文件已可见由 query 去重。
            writer.appendAsync(cachePath, serialize(snap))
                .whenComplete((v, err) -> pendingDates.remove(snap.date()));
        } catch (RuntimeException e) {
            pendingDates.remove(snap.date());
            throw e;
        }
    }

    private String serialize(Snapshot snap) {
            var sb = new StringBuilder();
            sb.append("{\"date\":\"").append(snap.date()).append("\"")
              .append(",\"ztCount\":").append(snap.ztCount())
              .append(",\"zbCount\":").append(snap.zbCount())
              .append(",\"dtCount\":").append(snap.dtCount())
              .append(",\"breakRate\":").append(snap.breakRate())
              .append(",\"maxHeight\":").append(snap.maxHeight())
              .append(",\"ladder\":{");
            boolean first = true;
            var sortedLadder = new TreeMap<>(snap.ladder());
            for (var e : sortedLadder.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
            }
            sb.append("},\"industryHeat\":[");
            first = true;
            var sortedHeat = new TreeMap<>(snap.industryHeat());
            for (var e : sortedHeat.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append("[\"").append(com.jujin.agent.config.DataUtils.escapeJson(e.getKey())).append("\",").append(e.getValue()).append("]");
            }
            sb.append("],\"topThemes\":[");
            first = true;
            for (String theme : snap.topThemes()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(com.jujin.agent.config.DataUtils.escapeJson(theme)).append('"');
            }
            sb.append("]}\n");
            return sb.toString();
    }

    /** 查询最近 N 天的快照集合（按日期升序）。 */
    public List<Snapshot> queryRecent(int nDays) {
        return queryRecent(nDays, MarketTime.today());
    }

    /** 查询 asOf 日期之前（含）的最近 N 天快照。 */
    public List<Snapshot> queryRecent(int nDays, LocalDate asOf) {
        var all = loadAll();
        // 过滤：日期 <= asOf，按日期排序
        return all.stream()
            .filter(s -> !s.date().isAfter(asOf))
            .sorted(Comparator.comparing(Snapshot::date))
            .skip(Math.max(0, all.stream().filter(s -> !s.date().isAfter(asOf)).count() - nDays))
            .toList();
    }

    /** 查询指定日期的单日快照。 */
    public Optional<Snapshot> query(LocalDate date) {
        return loadAll().stream()
            .filter(s -> s.date().equals(date))
            .findFirst();
    }

    // ── internal ──────────────────────────────

    private static List<String> parseStringList(com.jujin.freeway.commons.json.JsonObject obj, String key) {
        var arr = obj.getArray(key);
        if (arr == null) return List.of();
        var list = new ArrayList<String>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            String s = arr.getString(i);
            if (s != null && !s.isBlank()) list.add(s);
        }
        return List.copyOf(list);
    }

    private List<Snapshot> loadAll() {
        List<Snapshot> result = new ArrayList<>();
        if (!Files.exists(cachePath)) return result;
        try {
            for (String line : Files.readAllLines(cachePath)) {
                line = line.strip();
                if (line.isBlank()) continue;
                var obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String ds = obj.getString("date");
                if (ds == null) continue;
                LocalDate date = LocalDate.parse(ds);
                int ztCount = obj.getInt("ztCount") != null ? obj.getInt("ztCount") : 0;
                int zbCount = obj.getInt("zbCount") != null ? obj.getInt("zbCount") : 0;
                int dtCount = obj.getInt("dtCount") != null ? obj.getInt("dtCount") : 0;
                double breakRate = obj.getDouble("breakRate") != null ? obj.getDouble("breakRate") : 0;
                int maxHeight = obj.getInt("maxHeight") != null ? obj.getInt("maxHeight") : 0;
                var ladderObj = obj.getObject("ladder");
                Map<Integer, Integer> ladder = new LinkedHashMap<>();
                if (ladderObj != null) {
                    for (int board = 2; board <= 15; board++) {
                        String k = String.valueOf(board);
                        Integer count = ladderObj.getInt(k);
                        if (count != null && count > 0)
                            ladder.put(board, count);
                    }
                }
                var heatObj = obj.getArray("industryHeat");
                Map<String, Integer> industryHeat = new LinkedHashMap<>();
                if (heatObj != null) {
                    for (int i = 0; i < heatObj.size(); i++) {
                        var pair = heatObj.getArray(i);
                        if (pair != null && pair.size() >= 2) {
                            String name = pair.getString(0);
                            Integer count = pair.getInt(1);
                            if (name != null && count != null)
                                industryHeat.put(name, count);
                        }
                    }
                }
                result.add(new Snapshot(date, ztCount, zbCount, dtCount, breakRate, maxHeight, ladder, industryHeat,
                    parseStringList(obj, "topThemes")));
            }
        } catch (IOException e) {
            LOG.warn("LimitUpCache loadAll failed: {}", e.getMessage());
        }
        return result;
    }

    /** 关闭异步写队列；DataRuntimeWiring 在停机时调用。 */
    public void close() {
        writer.close();
    }

}
