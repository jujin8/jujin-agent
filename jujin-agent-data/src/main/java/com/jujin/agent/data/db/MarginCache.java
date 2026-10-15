package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.MarginClient;
import com.jujin.agent.data.StoragePaths;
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
 * 融资融券持久缓存 — {@code ~/.jujin-agent/market/margin/{code}.jsonl}。
 *
 * <p>与 {@link FundFlowCache}（存 LLM 文本）不同，本缓存存<b>结构化数字</b>：
 * 因子引擎按 (code, asOf) 直接读数值，不需要解析文本。LLM 侧由
 * {@link MarginClient#format} 在采集时把当日明细格式化为文本一并落盘
 * （{@code text} 字段），两个消费面共用一次采集。
 *
 * <p>每行一条记录：
 * <pre>{"date":"2026-10-13","financeBal":169.74,"financeNetBuy":-0.26,</pre>
 * <pre> "financeNetBuy5D":-3.44,"ratioPct":1.065,"secBal":2.61,"text":"..."}</pre>
 */
public final class MarginCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(MarginCache.class);

    private final Path dir;

    @Inject
    public MarginCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.MARKET_MARGIN);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 写入一日的一批股票明细（同日重复写=覆盖语义由读取侧去重保证，采集侧按增量采）。 */
    public void append(String code, List<MarginClient.MarginData> rows) {
        if (rows == null || rows.isEmpty()) return;
        var sb = new StringBuilder();
        String text = MarginClient.format(code, rows);
        for (var r : rows) {
            sb.append("{\"date\":\"").append(r.date()).append('"');
            appendNum(sb, "financeBal", r.financeBal());
            appendNum(sb, "financeBuy", r.financeBuy());
            appendNum(sb, "financeNetBuy", r.financeNetBuy());
            appendNum(sb, "financeNetBuy3D", r.financeNetBuy3D());
            appendNum(sb, "financeNetBuy5D", r.financeNetBuy5D());
            appendNum(sb, "financeNetBuy10D", r.financeNetBuy10D());
            appendNum(sb, "ratioPct", r.ratioPct());
            appendNum(sb, "secBal", r.secBal());
            if (!text.isEmpty()) {
                sb.append(",\"text\":\"").append(DataUtils.escapeJson(text)).append('"');
            }
            sb.append("}\n");
        }
        appendAsync(file(code), sb.toString());
    }

    private static void appendNum(StringBuilder sb, String key, BigDecimal v) {
        if (v == null) return;
        sb.append(',').append('"').append(key).append("\":").append(v.stripTrailingZeros().toPlainString());
    }

    /** 截至 asOf 的全部明细，按日期升序。无 asOf 数据源的因子据此截断。 */
    public List<MarginRecord> query(String code, LocalDate asOf) {
        var out = new ArrayList<MarginRecord>();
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
                    out.add(new MarginRecord(d,
                        bd(obj, "financeBal"), bd(obj, "financeBuy"), bd(obj, "financeNetBuy"),
                        bd(obj, "financeNetBuy3D"), bd(obj, "financeNetBuy5D"),
                        bd(obj, "financeNetBuy10D"), bd(obj, "ratioPct"), bd(obj, "secBal")));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("MarginCache query failed for {}: {}", code, e.getMessage());
        }
        out.sort((a, b) -> a.date().compareTo(b.date()));
        return out;
    }

    /** LLM 消费：截至 asOf 的格式化文本行（仅取有 text 的记录，最新的在前）。 */
    public List<String> queryText(String code, LocalDate asOf) {
        var out = new ArrayList<String>();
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
                    String text = obj.getString("text");
                    if (ds == null || text == null || text.isBlank()) continue;
                    if (LocalDate.parse(ds).isAfter(asOf)) continue;
                    out.add(text);
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("MarginCache queryText failed for {}: {}", code, e.getMessage());
        }
        return out;
    }

    /** 本地最新采集日期（供采集侧判增量，避免重复请求）。 */
    public Optional<LocalDate> latestDate(String code) {
        var rows = query(code, LocalDate.now());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(rows.size() - 1).date());
    }

    private static BigDecimal bd(JsonObject obj, String key) {
        var v = obj.getBigDecimal(key);
        return v;
    }

    /** 结构化两融记录 — 金额单位亿元，ratioPct 为百分比原值。 */
    public record MarginRecord(LocalDate date, BigDecimal financeBal, BigDecimal financeBuy,
                               BigDecimal financeNetBuy, BigDecimal financeNetBuy3D,
                               BigDecimal financeNetBuy5D, BigDecimal financeNetBuy10D,
                               BigDecimal ratioPct, BigDecimal secBal) {}

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
