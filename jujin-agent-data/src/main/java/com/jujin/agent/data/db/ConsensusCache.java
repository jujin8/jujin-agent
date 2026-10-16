package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/**
 * Date-keyed analyst consensus cache (一致预期).
 *
 * <p>Stores EPS/PE/PEG consensus estimates from analysts, stamped with
 * fetch date for tracking how expectations change over time.
 *
 * <p>Files: {@code ~/.jujin-agent/market/consensus/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.5,"pe":20.0,"peg":1.2}
 */
public final class ConsensusCache extends JsonlCacheBase {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ConsensusCache.class);

    private final Path dir;

    @Inject
    public ConsensusCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.MARKET_CONSENSUS);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append consensus estimates for a stock. */
    public void append(String code, LocalDate fetchDate, List<ConsensusRecord> records) {
        if (records == null || records.isEmpty()) return;
        var sb = new StringBuilder();
        for (var r : records) {
            sb.append("{\"date\":\"").append(fetchDate)
              .append("\",\"fiscalYear\":\"").append(escape(r.fiscalYear()))
              .append("\",\"analystCount\":").append(r.analystCount())
              .append(",\"eps\":").append(r.eps() != null ? r.eps() : "null")
              .append(",\"pe\":").append(r.pe() != null ? r.pe() : "null")
              .append(",\"peg\":").append(r.peg() != null ? r.peg() : "null")
              .append("}\n");
        }
        appendAsync(file(code), sb.toString());
    }

    /**
     * 结构化读取 — 截至 {@code asOf}（含）的一致预期快照，按采集日升序。
     *
     * <p>现有文件格式是一行一条记录（每条都带采集日 date），读取时按 date 分组为
     * {@link Snapshot}——同一采集日对同一财年的预测只应有一条（重复覆盖会去重）。
     * 这样因子引擎拿到的是"某采集日的全财年预测集合"，可直接算最新两财年增速
     * （EXPECT_PEG）与 20 日修正（EXPECT_REVISION），无需关心文件的物理行布局。
     */
    public List<Snapshot> querySnapshots(String code, LocalDate asOf) {
        // 同一采集日同一财年的重复行（同日重复采集）只保留最后一条 —
        // 否则"最近两财年"会取到同一财年两次，增速恒为 0，EXPECT_PEG 直接失效。
        var byDate = new LinkedHashMap<LocalDate, LinkedHashMap<String, ConsensusRecord>>();
        Path f = file(code);
        if (!Files.exists(f)) return List.of();
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds == null) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (d.isAfter(asOf)) continue;
                    Integer fy = obj.getInt("fiscalYear");
                    Integer cnt = obj.getInt("analystCount");
                    var eps = obj.getBigDecimal("eps");
                    var pe = obj.getBigDecimal("pe");
                    var peg = obj.getBigDecimal("peg");
                    String fyKey = fy != null ? String.valueOf(fy) : "?";
                    byDate.computeIfAbsent(d, k -> new LinkedHashMap<>())
                        .put(fyKey, new ConsensusRecord(fy != null ? String.valueOf(fy) : null,
                            cnt != null ? cnt : 0,
                            eps != null ? eps.doubleValue() : null,
                            pe != null ? pe.doubleValue() : null,
                            peg != null ? peg.doubleValue() : null));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("ConsensusCache querySnapshots failed for {}: {}", code, e.getMessage());
        }
        var out = new ArrayList<Snapshot>();
        for (var e : byDate.entrySet()) {
            var recs = new ArrayList<>(e.getValue().values());
            recs.sort(java.util.Comparator.comparing(ConsensusRecord::fiscalYear));
            out.add(new Snapshot(e.getKey(), List.copyOf(recs)));
        }
        return out;
    }

    /** Query consensus history as-of a date. Returns formatted strings. */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf)) {
                        String fy = obj.getString("fiscalYear");
                        Integer cnt = obj.getInt("analystCount");
                        var eps = obj.getBigDecimal("eps");
                        var pe = obj.getBigDecimal("pe");
                        results.add(String.format("FY%s %d家 EPS:%.2f PE:%.1f",
                            fy != null ? fy : "?", cnt != null ? cnt : 0,
                            eps != null ? eps.doubleValue() : 0,
                            pe != null ? pe.doubleValue() : 0));
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("ConsensusCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    /** 最近一次采集日期（供采集侧判 stale，避免重复拉取）。 */
    public Optional<LocalDate> latestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        LocalDate max = null;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    String ds = JsonUtils.parseObject(line).getString("date");
                    if (ds == null) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (max == null || d.isAfter(max)) max = d;
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("ConsensusCache latestDate failed for {}: {}", code, e.getMessage());
        }
        return Optional.ofNullable(max);
    }

    /** 一条一致预期记录（每股口径）。 */
    public record ConsensusRecord(String fiscalYear, int analystCount,
                                  Double eps, Double pe, Double peg) {}

    /**
     * 一个采集日的全财年预测集合。
     *
     * @param date    采集日（该日东财页面对应的预测值）
     * @param records 各财年预测（fiscalYear 升序）
     */
    public record Snapshot(LocalDate date, List<ConsensusRecord> records) {}

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
