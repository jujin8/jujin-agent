package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.DatedLine;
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
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.jujin-agent/market/fundflow/{code}.jsonl}
 * Each line: {"date":"2026-06-25","content":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundFlowCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundFlowCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.MARKET_FUNDFLOW);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append fund flow data for a stock on a specific date. */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;

        String line = "{\"date\":\"" + date + "\",\"content\":\""
            + DataUtils.escapeJson(content) + "\"}\n";
        appendAsync(file(code), line);
    }

    /** Earliest fund flow date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Latest fund flow date（文件按日期追加，只读尾行）。Empty if no cache file. */
    public Optional<LocalDate> latestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try (var lines = Files.lines(f)) {
            String last = null;
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (!line.isBlank()) last = line;
            }
            if (last != null) {
                JsonObject obj = JsonUtils.parseObject(last);
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Query fund flow data as-of a specific date. */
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
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("content"));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundFlowCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    /**
     * 读取该股票全部资金流行（按日期升序），供批量预计算一次性加载后在内存中按日期截断。
     *
     * <p>对比 {@link #query} 的逐次全文件重读 + 逐行 JSON 解析，
     * 本方法把成本分摊到每股票一次，高频批量场景（预计算 5534×N 次调用）收益显著。
     */
    public List<DatedLine> queryAll(String code) {
        var results = new ArrayList<DatedLine>();
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null) {
                        results.add(new DatedLine(LocalDate.parse(ds), obj.getString("content")));
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundFlowCache queryAll failed for {}: {}", code, e.getMessage());
        }
        // 稳定排序：文件按天追加基本有序，防御乱序（同日期保持原序）
        results.sort(java.util.Comparator.comparing(DatedLine::date));
        return results;
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
