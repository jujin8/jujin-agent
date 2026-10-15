package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.ValuationClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 估值历史持久缓存 — {@code ~/.jujin-agent/market/valuation/{code}.jsonl}。
 *
 * <p>与 {@link MarginCache} 同款：结构化数字一行一日，供因子引擎按
 * {@code asOf} 截断（分位因子只能看历史，不能看未来）。
 */
public final class ValuationCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(ValuationCache.class);

    private final Path dir;

    @Inject
    public ValuationCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.MARKET_VALUATION);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 写入一批日估值（同日重复写=覆盖语义由读取侧去重）。 */
    public void append(String code, List<ValuationClient.Valuation> rows) {
        if (rows == null || rows.isEmpty()) return;
        var sb = new StringBuilder();
        for (var r : rows) {
            sb.append("{\"date\":\"").append(r.date()).append('"');
            appendNum(sb, "peTtm", r.peTtm());
            appendNum(sb, "pbMrq", r.pbMrq());
            appendNum(sb, "psTtm", r.psTtm());
            appendNum(sb, "pcfOcfTtm", r.pcfOcfTtm());
            appendNum(sb, "totalMcap", r.totalMcap());
            sb.append("}\n");
        }
        appendAsync(file(code), sb.toString());
    }

    private static void appendNum(StringBuilder sb, String key, BigDecimal v) {
        if (v == null) return;
        sb.append(',').append('"').append(key).append("\":").append(v.stripTrailingZeros().toPlainString());
    }

    /** 截至 asOf 的估值序列（升序）。 */
    public List<ValuationRecord> query(String code, LocalDate asOf) {
        var out = new ArrayList<ValuationRecord>();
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
                    if (ds == null) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (d.isAfter(asOf)) continue;
                    out.add(new ValuationRecord(d,
                        bd(obj, "peTtm"), bd(obj, "pbMrq"), bd(obj, "psTtm"),
                        bd(obj, "pcfOcfTtm"), bd(obj, "totalMcap")));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("ValuationCache query failed for {}: {}", code, e.getMessage());
        }
        out.sort((a, b) -> a.date().compareTo(b.date()));
        return out;
    }

    /** 本地最新采集日期（增量采集用）。 */
    public Optional<LocalDate> latestDate(String code) {
        var rows = query(code, LocalDate.now());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(rows.size() - 1).date());
    }

    private static BigDecimal bd(JsonObject obj, String key) {
        return obj.getBigDecimal(key);
    }

    /** 一日估值记录。 */
    public record ValuationRecord(LocalDate date, BigDecimal peTtm, BigDecimal pbMrq,
                                  BigDecimal psTtm, BigDecimal pcfOcfTtm,
                                  BigDecimal totalMcap) {}

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
