package com.jujin.agent.storage.db;

import com.jujin.agent.storage.model.Announcement;
import com.jujin.agent.storage.DataUtils;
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
 * Date-keyed announcement cache for 巨潮资讯 (cninfo.com.cn).
 *
 * <p>Each line captures a single announcement with its type, title,
 * and PDF URL, stamped with the fetch date for backtest replay.
 *
 * <p>Files: {@code ~/.jujin-agent/market/announcements/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","title":"...","type":"...","pdf":"..."}
 */
public final class AnnouncementsCache extends JsonlCacheBase implements com.jujin.agent.storage.port.AnnouncementPort {

    private static final Logger LOG = LoggerFactory.getLogger(AnnouncementsCache.class);

    /** 落 `event.db.announcements` —— 原 `market/announcements/<code>.jsonl` 已退役。 */
    private final PayloadStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public AnnouncementsCache(PayloadStore store) {
        this.store = store;
    }

    /** Append announcements for a stock. */
    public void append(String code, List<Announcement> announcements, LocalDate fetchDate) {
        if (announcements == null || announcements.isEmpty()) return;
        var sb = new StringBuilder();
        for (var a : announcements) {
            sb.append("{\"date\":\"").append(fetchDate)
              .append("\",\"title\":\"").append(escape(a.title()))
              .append("\",\"type\":\"").append(escape(a.typeName()))
              .append("\",\"pdf\":\"").append(escape(a.pdfUrl() != null ? a.pdfUrl() : "")).append("\"}\n");
        }
        for (String line : sb.toString().split("\n")) {
            if (!line.isBlank()) store.upsert("announcements", code, fetchDate, line);
        }
    }

    /** 查询 as-of 日及之前的公告。 */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        for (var row : store.queryAsOf("announcements", code, asOf)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.payload());
                if (obj == null) continue;
                String ds = obj.getString("date");
                if (ds != null && !LocalDate.parse(ds).isAfter(asOf)) {
                    results.add("[" + obj.getString("type") + "] " + obj.getString("title"));
                }
            } catch (Exception ignored) {}
        }
        return results;
    }

    /**
     * 区间内的公告（结构化）。
     *
     * <p>与 {@link #query} 的区别：那个返回拼好的展示串，只够"塞进 prompt"；
     * 简报要按日期排序、要显示日期，所以这里返回 {@link com.jujin.agent.storage.port.AnnouncementPort.Item}。
     */
    @Override
    public List<com.jujin.agent.storage.port.AnnouncementPort.Item> recent(
            String code, LocalDate since, LocalDate asOf) {
        var out = new ArrayList<com.jujin.agent.storage.port.AnnouncementPort.Item>();
        for (var row : store.queryAsOf("announcements", code, asOf)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.payload());
                if (obj == null) continue;
                String ds = obj.getString("date");
                if (ds == null) continue;
                LocalDate d = LocalDate.parse(ds.length() > 10 ? ds.substring(0, 10) : ds);
                if (d.isBefore(since) || d.isAfter(asOf)) continue;
                out.add(new com.jujin.agent.storage.port.AnnouncementPort.Item(
                    d, obj.getString("title"), obj.getString("type")));
            } catch (Exception ignored) {
                // 单行坏了跳过 —— 一条公告的脏数据不该让整段简报消失
            }
        }
        out.sort(java.util.Comparator.comparing(com.jujin.agent.storage.port.AnnouncementPort.Item::date));
        return out;
    }

    /** 最新公告日期（新鲜度判定）。 */
    public Optional<LocalDate> latestDate(String code) {
        return store.latest("announcements", code);
    }


    /** 最早公告日期。 */
    public Optional<LocalDate> earliestDate(String code) {
        return store.earliest("announcements", code);
    }


    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
