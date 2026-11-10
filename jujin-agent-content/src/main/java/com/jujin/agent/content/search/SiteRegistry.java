package com.jujin.agent.content.search;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 站点配方表 —— **配置驱动**，内置几个只作为起步样例。
 *
 * <p>配置位置：{@code ~/.jujin-agent/config.json} 的 {@code websearch.sites}：
 * <pre>
 * {"websearch":{"sites":{
 *    "eastmoney":{"title":"东方财富","url":"https://so.eastmoney.com/web/s?keyword={q}","params":["q"]}
 * }}}
 * </pre>
 *
 * <p>为什么放配置而不是硬编码：站点模板是最容易过期的东西（改版、换参数名、下线）。
 * 硬编码等于把"下次改版要发版"写进设计；放配置则改一行 JSON 即可，
 * 读不到/写坏了就退回内置样例，工具仍然可用。
 *
 * <p>覆盖规则：配置里同 id 的站点覆盖内置；不同 id 追加。
 */
public final class SiteRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(SiteRegistry.class);
    static final String CONFIG_FILE = "config.json";

    private final Map<String, SiteSpec> sites;

    @Inject
    public SiteRegistry(@Inject("homeDir") Path homeDir) {
        this.sites = load(homeDir);
    }

    /** 测试用：直接给一份表。 */
    public SiteRegistry(Map<String, SiteSpec> sites) {
        this.sites = Map.copyOf(sites);
    }

    private static Map<String, SiteSpec> load(Path homeDir) {
        var merged = new LinkedHashMap<>(Sites.defaults());
        Path file = homeDir == null ? null : homeDir.resolve(CONFIG_FILE);
        if (file == null || !Files.isRegularFile(file)) return Map.copyOf(merged);
        try {
            JsonObject root = JsonUtils.parseObject(Files.readString(file));
            JsonObject web = root.getObject("websearch");
            JsonObject sites = web == null ? null : web.getObject("sites");
            if (sites == null) return Map.copyOf(merged);
            for (String id : sites.keySet()) {
                JsonObject o = sites.getObject(id);
                if (o == null) continue;
                String url = o.getString("url");
                if (url == null || !url.startsWith("http")) {
                    LOG.warn("[sites] 忽略 {}：url 缺失或不是 http(s)", id);
                    continue;
                }
                var params = new LinkedHashSet<String>();
                JsonArray arr = o.getArray("params");
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) params.add(arr.getString(i));
                }
                try {
                    merged.put(id, new SiteSpec(id, o.getString("title") == null ? id : o.getString("title"),
                        url, params));
                } catch (IllegalArgumentException e) {
                    // 单条写坏不能拖垮整张表 —— 但要留下痕迹，否则"我配了却不生效"无从查起
                    LOG.warn("[sites] 忽略 {}：{}", id, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("[sites] 读取 {} 失败，使用内置样例：{}", file, e.toString());
        }
        return Map.copyOf(merged);
    }

    public Optional<SiteSpec> find(String id) {
        return id == null ? Optional.empty()
            : Optional.ofNullable(sites.get(id.trim().toLowerCase(java.util.Locale.ROOT)));
    }

    public List<String> ids() {
        return List.copyOf(sites.keySet());
    }
}
