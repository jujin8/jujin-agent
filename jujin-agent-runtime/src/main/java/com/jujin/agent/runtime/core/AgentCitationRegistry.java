package com.jujin.agent.runtime.core;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 引用来源登记处 —— 把 provider 返回的 citation/annotation 收敛成可展示的列表。
 *
 * <p>不同兼容网关的引用形状并不统一：OpenAI 的 {@code message.annotations[]}
 * 把 URL 放在 {@code url_citation} 里；也有网关直接给 {@code citations:["url"]}。
 * 这里只认 URL，标题/被引正文有就带上；**按规范化 URL 去重并保持首次出现顺序**。
 *
 * <p>规范化处理：scheme/host 小写、去掉 {@code www.}、默认端口、fragment，
 * 去掉 {@code utm_*} 跟踪参数，其余 query 排序。同一个页面即使被 provider 加了
 * 跟踪参数、换了大小写或 www，也只保留一条来源。
 *
 * <p>引用文本不参与模型协议回放（历史里不发 citations），它只用于展示与审计。
 */
public final class AgentCitationRegistry {

    private final Map<String, AgentCitation> byUrl = new LinkedHashMap<>();

    public void add(AgentCitation citation) {
        if (citation == null) return;
        String url = canonicalUrl(citation.url());
        if (url.isEmpty()) return;
        var previous = byUrl.get(url);
        if (previous == null) {
            byUrl.put(url, new AgentCitation(citation.id(), url, citation.title(),
                citation.citedText(), citation.siteName(), citation.publishedAt(),
                citation.summary(), citation.startIndex(), citation.endIndex()));
            return;
        }
        // 同一规范化 URL 只补空字段，不覆盖先到的标题/正文/编号。
        String id = previous.id().isBlank() ? citation.id() : previous.id();
        String title = previous.title().isBlank() ? citation.title() : previous.title();
        String cited = previous.citedText().isBlank() ? citation.citedText() : previous.citedText();
        String site = previous.siteName().isBlank() ? citation.siteName() : previous.siteName();
        String published = previous.publishedAt().isBlank()
            ? citation.publishedAt() : previous.publishedAt();
        String summary = previous.summary().isBlank() ? citation.summary() : previous.summary();
        int start = previous.startIndex() >= 0 ? previous.startIndex() : citation.startIndex();
        int end = previous.endIndex() >= 0 ? previous.endIndex() : citation.endIndex();
        byUrl.put(url, new AgentCitation(id, url, title, cited, site, published, summary,
            start, end));
    }

    /**
     * 引用 URL 的规范化键/展示值。
     *
     * <p>只处理 http/https；文档 id、相对路径等原样保留（trim 后）。
     * 非法 URL 不抛异常，退回原字符串 —— 引用展示不能因一个坏链接整条失败。
     */
    static String canonicalUrl(String raw) {
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty()) return "";
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            return value;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()) return value;
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return value;

        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) host = host.substring(4);
        int port = uri.getPort();
        if ((scheme.equals("http") && port == 80)
                || (scheme.equals("https") && port == 443)) {
            port = -1;
        }
        String query = canonicalQuery(uri.getRawQuery());

        var out = new StringBuilder(value.length());
        out.append(scheme).append("://");
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            out.append(uri.getRawUserInfo()).append('@');
        }
        out.append(host);
        if (port >= 0) out.append(':').append(port);
        if (uri.getRawPath() != null) out.append(uri.getRawPath());
        if (!query.isEmpty()) out.append('?').append(query);
        return out.toString();
    }

    private static String canonicalQuery(String raw) {
        if (raw == null || raw.isBlank()) return "";
        var kept = new ArrayList<String>();
        for (String pair : raw.split("&", -1)) {
            if (pair.isBlank()) continue;
            int eq = pair.indexOf('=');
            String name = (eq < 0 ? pair : pair.substring(0, eq)).toLowerCase(Locale.ROOT);
            if (name.startsWith("utm_")) continue;
            kept.add(pair);
        }
        kept.sort(String::compareTo);
        return String.join("&", kept);
    }

    public void addAll(List<AgentCitation> citations) {
        if (citations == null) return;
        for (var c : citations) add(c);
    }

    /** 从一个响应/增量对象里读取 annotations 与 citations（两种常见形状都收）。 */
    public void addFrom(JsonObject source) {
        if (source == null) return;
        addPayload(source.get("annotations"));
        addPayload(source.get("citations"));
    }

    public List<AgentCitation> citations() {
        return List.copyOf(byUrl.values());
    }

    public boolean isEmpty() {
        return byUrl.isEmpty();
    }

    public int size() {
        return byUrl.size();
    }

    private void addPayload(Object payload) {
        if (payload instanceof JsonArray array) {
            for (int i = 0; i < array.size(); i++) addItem(array.get(i));
            return;
        }
        addItem(payload);
    }

    private void addItem(Object item) {
        if (item == null) return;
        if (item instanceof String url) {
            add(new AgentCitation(url, "", ""));
            return;
        }
        if (!(item instanceof JsonObject object)) return;
        // OpenAI 常见形状：{"type":"url_citation","url_citation":{...}}
        Object nested = object.get("url_citation");
        if (nested instanceof JsonObject urlCitation) {
            addObject(urlCitation);
        }
        addObject(object);
    }

    private void addObject(JsonObject object) {
        String url = firstString(object, "url", "link", "source_url");
        if (url == null || url.isBlank()) return;
        String title = firstString(object, "title", "name");
        String cited = firstString(object, "cited_text", "text");
        String site = firstString(object, "site_name", "siteName", "site", "source");
        String published = firstString(object,
            "published_at", "publishedAt", "page_age", "date", "dated");
        String summary = firstString(object, "summary", "snippet", "description");
        int start = firstInt(object, "start_index", "startIndex");
        int end = firstInt(object, "end_index", "endIndex");
        add(new AgentCitation("", url, title == null ? "" : title,
            cited == null ? "" : cited, site == null ? "" : site,
            published == null ? "" : published, summary == null ? "" : summary,
            start, end));
    }

    private static int firstInt(JsonObject object, String... keys) {
        for (String key : keys) {
            Object value = object.get(key);
            if (value instanceof Number n) return n.intValue();
            if (value instanceof String s) {
                try { return Integer.parseInt(s.strip()); }
                catch (NumberFormatException ignored) { }
            }
        }
        return -1;
    }

    private static String firstString(JsonObject object, String... keys) {
        for (String key : keys) {
            Object value = object.get(key);
            if (value instanceof String s && !s.isBlank()) return s;
        }
        return null;
    }

    /** 从事件/HTTP 的 map 列表读回引用（SessionStore 历史回放用）。 */
    public static List<AgentCitation> fromMaps(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        var registry = new AgentCitationRegistry();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) continue;
            String url = stringValue(map.get("url"));
            if (url.isBlank()) continue;
            registry.add(new AgentCitation(
                stringValue(map.get("id")),
                url,
                stringValue(map.get("title")),
                stringValue(map.get("citedText")),
                stringValue(map.get("siteName")),
                stringValue(map.get("publishedAt")),
                stringValue(map.get("summary")),
                intValue(map.get("startIndex")),
                intValue(map.get("endIndex"))));
        }
        return registry.citations();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intValue(Object value) {
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s) {
            try { return Integer.parseInt(s.strip()); }
            catch (NumberFormatException ignored) { }
        }
        return -1;
    }

    /** 便捷入口：独立解析一个响应对象（不保留登记处）。 */
    public static List<AgentCitation> parse(JsonObject source) {
        var registry = new AgentCitationRegistry();
        registry.addFrom(source);
        return registry.citations();
    }

    /** 便于事件/HTTP 序列化：URL/标题/被引正文三个稳定字段。 */
    public static List<Map<String, Object>> toMaps(List<AgentCitation> citations) {
        if (citations == null || citations.isEmpty()) return List.of();
        var out = new ArrayList<Map<String, Object>>(citations.size());
        for (var c : citations) {
            var m = new LinkedHashMap<String, Object>();
            if (!c.id().isBlank()) m.put("id", c.id());
            m.put("url", c.url());
            m.put("title", c.title());
            if (!c.citedText().isBlank()) m.put("citedText", c.citedText());
            if (!c.siteName().isBlank()) m.put("siteName", c.siteName());
            if (!c.publishedAt().isBlank()) m.put("publishedAt", c.publishedAt());
            if (!c.summary().isBlank()) m.put("summary", c.summary());
            if (c.startIndex() >= 0) m.put("startIndex", c.startIndex());
            if (c.endIndex() >= 0) m.put("endIndex", c.endIndex());
            out.add(m);
        }
        return List.copyOf(out);
    }
}
