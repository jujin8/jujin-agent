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

    /** 单条摘要上限：summary 可能整篇返回，不能让它吃掉整个上下文。 */
    static final int MAX_SNIPPET_CHARS = 600;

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

    /**
     * DeepSeek：{@code {"results":[{"title","url","snippet","summary","content","date",
     * "rerank_score","authority"}]}}。
     *
     * <p>正文取值顺序 {@code summary → snippet → content}：summary 是给模型写的 600–800 字，
     * snippet 只有 100–200 字，content 要 {@code need_content=true} 才有。**不编时间**：
     * {@code date} 解析不出来就留 null。
     */
    public static List<SearchHit> fromDeepSeek(String body, int limit) {
        var out = new ArrayList<SearchHit>();
        JsonObject root = JsonUtils.parseObject(body);
        JsonArray results = root.getArray("results");
        if (results == null) return out;
        for (int i = 0; i < results.size() && out.size() < limit; i++) {
            JsonObject o = results.getObject(i);
            if (o == null) continue;
            String url = o.getString("url");
            if (url == null || url.isBlank()) continue;
            // summary 名义上 600–800 字，实测可能**就是整篇正文**（2026-11-11 真实调用：
            // 一条三季报的 summary 带回了全文）。这里截到 600 字：搜索结果的用途是
            // "知道发生了什么、值不值得点开"，全文要 web_fetch 去取。
            String raw = text(o.getString("summary"),
                text(o.getString("snippet"), text(o.getString("content"), "")));
            String snippet = raw.length() <= MAX_SNIPPET_CHARS ? raw
                : raw.substring(0, MAX_SNIPPET_CHARS) + "…";
            out.add(new SearchHit(
                text(o.getString("title"), url),
                url,
                snippet,
                parseInstant(o.getString("date")),
                o.getDouble("rerank_score")));
        }
        return out;
    }

    private static String text(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }

    /**
     * provider 的时间格式不统一，解析不出来就当没有 —— **不编时间**。
     *
     * <p>两种都要认：完整 ISO 时间（Tavily 的 {@code published_date}）与**只有日期**
     * （DeepSeek 的 {@code date}=2026-11-10）。后者的时间部分补 00:00 UTC —— 只用于排序与
     * 展示，不参与"截止到哪天"的判断（那个用 {@code LocalDate}）。
     */
    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ignored) {
            // 落到下面按日期解析
        }
        try {
            return java.time.LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
