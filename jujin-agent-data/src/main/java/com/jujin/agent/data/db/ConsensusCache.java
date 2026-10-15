package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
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

    private static final Logger LOG = LoggerFactory.getLogger(ConsensusCache.class);

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public ConsensusCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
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

    /**
     * 结构化读取 — 截至 {@code asOf}（含）的全部一致预期快照，按采集日升序。
     *
     * <p>与 {@link #query}（给人看的格式化文本）不同，本方法给因子引擎消费：
     * 每个 {@link Snapshot} 带采集日，调用方按"每个 fiscalYear 取最新一条"
     * 即可得到 asOf 时点的预期快照——同一文件里同一天可能有多条采集记录，
     * 时序语义由 date 承载，不做聚合。
     *
     * <p>无 asOf 数据源的因子（如"预期修正"= EPS 预测 20 日变化）依赖本方法的
     * 日期序列，因此采集必须按日连续（见 ConsensusCollector / 调度任务）。
     */
    public List<Snapshot> querySnapshots(String code, LocalDate asOf) {
        var out = new ArrayList<Snapshot>();
        Path f = file(code);
        if (!Files.exists(f)) return out;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds == null || LocalDate.parse(ds).isAfter(asOf)) continue;
                    out.add(new Snapshot(
                        LocalDate.parse(ds),
                        obj.getString("fiscalYear"),
                        obj.getInt("analystCount") != null ? obj.getInt("analystCount") : 0,
                        obj.getBigDecimal("eps") != null ? obj.getBigDecimal("eps").doubleValue() : null,
                        obj.getBigDecimal("pe") != null ? obj.getBigDecimal("pe").doubleValue() : null,
                        obj.getBigDecimal("peg") != null ? obj.getBigDecimal("peg").doubleValue() : null));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("ConsensusCache querySnapshots failed for {}: {}", code, e.getMessage());
        }
        out.sort(java.util.Comparator.comparing(Snapshot::date));
        return out;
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

    /** 一条一致预期快照 — 采集日 + 财年 + 覆盖机构数 + EPS/PE/PEG 一致预期。 */
    public record Snapshot(LocalDate date, String fiscalYear, int analystCount,
                           Double eps, Double forwardPe, Double peg) {}


    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }

    /** Consensus estimate record. */
    public record ConsensusRecord(String fiscalYear, int analystCount,
                                  Double eps, Double pe, Double peg) {}
}
