package com.jujin.agent.content.search;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * provider 的 JSON 方言 → {@link SearchHit} 的唯一翻译层。
 *
 * <p>单独成类是为了**可测**：解析不碰网络，喂一段固定 JSON 就能断言。
 * 搜索 provider 的线上行为受配额、区域、限流影响，很难在单测里复现；
 * 但"拿到这段 JSON 会不会解析错"是确定的，那部分必须钉死。
 */
public final class Hits {

    private Hits() {}

    /** Tavily：{@code {"results":[{"title","url","content","score","published_date"}]}} */
    public static List<SearchHit> fromTavily(String body, int limit) {
        var out = new ArrayList<SearchHit>();
        JsonObject root = JsonUtils.parseObject(body);
        JsonArray results = root.getArray("results");
        if (results == null) return out;
        for (int i = 0; i < results.size() && out.size() < limit; i++) {
            JsonObject o = results.getObject(i);
            if (o == null) continue;
            String url = o.getString("url");
            if (url == null || url.isBlank()) continue;
            out.add(new SearchHit(
                text(o.getString("title"), url),
                url,
                text(o.getString("content"), ""),
                parseInstant(o.getString("published_date")),
                o.getDouble("score")));
        }
        return out;
    }

    /** Brave：{@code {"web":{"results":[{"title","url","description","age","page_age"}]}} */
    public static List<SearchHit> fromBrave(String body, int limit) {
        var out = new ArrayList<SearchHit>();
        JsonObject root = JsonUtils.parseObject(body);
        JsonObject web = root.getObject("web");
        if (web == null) return out;
        JsonArray results = web.getArray("results");
        if (results == null) return out;
        for (int i = 0; i < results.size() && out.size() < limit; i++) {
            JsonObject o = results.getObject(i);
            if (o == null) continue;
            String url = o.getString("url");
            if (url == null || url.isBlank()) continue;
            out.add(new SearchHit(
                text(o.getString("title"), url),
                url,
                text(o.getString("description"), ""),
                parseInstant(o.getString("page_age")),
                null));
        }
        return out;
    }

    private static String text(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }

    /** provider 的时间格式不统一，解析不出来就当没有 —— **不编时间**。 */
    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
