package com.jujin.agent.storage.db;

import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.model.NewsArticle;
import com.jujin.agent.storage.StoragePaths;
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
 * Date-keyed news cache for point-in-time backtest replay.
 * Files: {@code ~/.jujin-agent/market/news/{code}.jsonl}
 * Each line: {"date":"2026-06-25","title":"...","text":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class NewsCache extends JsonlCacheBase implements com.jujin.agent.storage.port.NewsPort {

    private static final Logger LOG = LoggerFactory.getLogger(NewsCache.class);

    /** 落 `event.db.news` —— 原 `market/news/<code>.jsonl` 追加已退役。 */
    private final PayloadStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public NewsCache(PayloadStore store) {
        this.store = store;
    }

    /** Append articles for a stock. Filters to only the fetch date. */
    public void append(String code, List<NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;

        var sb = new StringBuilder();
        for (var a : articles) {
            if (a.date() == null) continue;
            sb.append("{\"date\":\"").append(escape(a.date().toString()))
              .append("\",\"title\":\"").append(escape(a.title()))
              .append("\",\"text\":\"").append(escape(a.summary()))
              .append("\"}\n");
        }
        // 一次 append = 一个 (code, fetchDate) 批：同一日期重采会**覆盖**而不是堆行
        for (String line : sb.toString().split("\n")) {
            if (!line.isBlank()) store.upsert("news", code, fetchDate, line);
        }
    }

    /** 查询 as-of 日及之前发布的新闻。 */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        for (String line : payloads(code, asOf)) {
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                    results.add(obj.getString("title") + " — " + obj.getString("text"));
            } catch (Exception ignored) {}
        }
        return results;
    }

    /** 全部新闻行（升序），供批量预计算一次性加载后在内存里按日期截断。 */
    public List<DatedLine> queryAll(String code) {
        var results = new ArrayList<DatedLine>();
        for (String line : payloads(code, null)) {
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) {
                    results.add(new DatedLine(LocalDate.parse(ds),
                        obj.getString("title") + " — " + obj.getString("text")));
                }
            } catch (Exception ignored) {}
        }
        results.sort(java.util.Comparator.comparing(DatedLine::date));
        return results;
    }

    /** 最早一条新闻日期（没有则空 —— 不给假日期）。 */
    public Optional<LocalDate> earliestDate(String code) {
        return store.earliest("news", code);
    }

    /** 最新一条新闻日期（新鲜度判定用）。 */
    public Optional<LocalDate> latestDate(String code) {
        return store.latest("news", code);
    }

    /** 取原始 JSON 行；{@code asOf == null} 表示全部。 */
    private List<String> payloads(String code, LocalDate asOf) {
        var rows = asOf == null ? store.all("news", code) : store.queryAsOf("news", code, asOf);
        return rows.stream().map(PayloadStore.Row::payload).toList();
    }

    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
