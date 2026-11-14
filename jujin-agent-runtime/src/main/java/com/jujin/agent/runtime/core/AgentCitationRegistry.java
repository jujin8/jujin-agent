package com.jujin.agent.runtime.core;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 引用来源登记处 —— 把 provider 返回的 citation/annotation 收敛成可展示的列表。
 *
 * <p>不同兼容网关的引用形状并不统一：OpenAI 的 {@code message.annotations[]}
 * 把 URL 放在 {@code url_citation} 里；也有网关直接给 {@code citations:["url"]}。
 * 这里只认 URL，标题/被引正文有就带上；**按 URL 去重并保持首次出现顺序**。
 *
 * <p>引用文本不参与模型协议回放（历史里不发 citations），它只用于展示与审计。
 */
public final class AgentCitationRegistry {

    private final Map<String, AgentCitation> byUrl = new LinkedHashMap<>();

    public void add(AgentCitation citation) {
        if (citation == null) return;
        String url = citation.url() == null ? "" : citation.url().strip();
        if (url.isEmpty()) return;
        var previous = byUrl.get(url);
        if (previous == null) {
            byUrl.put(url, new AgentCitation(citation.id(), url, citation.title(),
                citation.citedText()));
            return;
        }
        // 同一 URL 只补空字段，不覆盖先到的标题/正文/编号。
        String id = previous.id().isBlank() ? citation.id() : previous.id();
        String title = previous.title().isBlank() ? citation.title() : previous.title();
        String cited = previous.citedText().isBlank() ? citation.citedText() : previous.citedText();
        byUrl.put(url, new AgentCitation(id, url, title, cited));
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
        add(new AgentCitation(url, title == null ? "" : title, cited == null ? "" : cited));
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
                stringValue(map.get("citedText"))));
        }
        return registry.citations();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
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
            out.add(m);
        }
        return List.copyOf(out);
    }
}
