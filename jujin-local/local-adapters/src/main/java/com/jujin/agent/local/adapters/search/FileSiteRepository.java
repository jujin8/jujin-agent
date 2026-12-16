package com.jujin.agent.local.adapters.search;

import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.content.search.SiteRepository;
import com.jujin.agent.content.search.SiteSpec;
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
import java.util.Map;

/** config.json-backed site recipes; malformed entries are skipped individually. */
public final class FileSiteRepository implements SiteRepository {

    private static final Logger LOG = LoggerFactory.getLogger(FileSiteRepository.class);
    static final String CONFIG_FILE = "config.json";

    private final Path homeDir;

    @Inject
    public FileSiteRepository(@Inject("homeDir") Path homeDir) {
        this.homeDir = homeDir;
    }

    @Override
    public Map<String, SiteSpec> loadUserSites() {
        Path file = homeDir.resolve(CONFIG_FILE);
        if (!Files.isRegularFile(file)) return Map.of();
        try {
            JsonObject root = JsonUtils.parseObject(Files.readString(file));
            JsonObject web = root == null ? null : root.getObject("websearch");
            JsonObject sites = web == null ? null : web.getObject("sites");
            if (sites == null) return Map.of();
            var out = new LinkedHashMap<String, SiteSpec>();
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
                    out.put(id, new SiteSpec(id,
                        o.getString("title") == null ? id : o.getString("title"), url, params));
                } catch (IllegalArgumentException e) {
                    LOG.warn("[sites] 忽略 {}：{}", id, e.getMessage());
                }
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            LOG.warn("[sites] 读取 {} 失败，使用内置样例：{}", file, e.toString());
            return Map.of();
        }
    }

    @Override
    public void saveUserSites(Map<String, SiteSpec> userSites) {
        Path file = homeDir.resolve(CONFIG_FILE);
        synchronized (com.jujin.agent.config.AgentConfigLoader.CONFIG_WRITE_LOCK) {
            JsonObject root = readForWrite(file);
            JsonObject web = root.getObject("websearch");
            if (web == null) { web = JsonUtils.object(); root.put("websearch", web); }
            var sitesNode = JsonUtils.object();
            userSites.forEach((id, spec) -> sitesNode.put(id, toJson(spec)));
            web.put("sites", sitesNode);
            try {
                AtomicFile.writeString(file, JsonUtils.toJson(root));
            } catch (java.io.IOException e) {
                throw new IllegalStateException("写入 config.json 失败：" + e.getMessage(), e);
            }
        }
    }

    private static JsonObject readForWrite(Path file) {
        if (!Files.isRegularFile(file)) return JsonUtils.object();
        try {
            JsonObject root = JsonUtils.parseObject(Files.readString(file));
            return root == null ? JsonUtils.object() : root;
        } catch (Exception e) {
            throw new IllegalStateException("config.json 无法解析（" + e.getMessage()
                + "），为免覆盖你的配置，本次不写入。请先修好 " + file);
        }
    }

    private static JsonObject toJson(SiteSpec spec) {
        var o = JsonUtils.object();
        o.put("title", spec.title());
        o.put("url", spec.urlTemplate());
        var arr = JsonUtils.array();
        spec.params().forEach(arr::add);
        o.put("params", arr);
        return o;
    }
}
