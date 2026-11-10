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

    /** 来源：内置样例（只读） / 用户配置（可改）。 */
    public enum Source { BUILTIN, USER }

    /** 条目 = 配方 + 来源（界面要显示"这条能不能改"）。 */
    public record Entry(SiteSpec spec, Source source) {}

    private final Path homeDir;
    private volatile Map<String, SiteSpec> sites;

    @Inject
    public SiteRegistry(@Inject("homeDir") Path homeDir) {
        this.homeDir = homeDir;
        this.sites = load(homeDir);
    }

    /** 测试用：直接给一份表。 */
    public SiteRegistry(Map<String, SiteSpec> sites) {
        this.homeDir = null;
        this.sites = Map.copyOf(sites);
    }

    /** 合并视图（内置 + 用户），带上来源供界面区分。 */
    public java.util.List<Entry> entries() {
        var builtin = Sites.defaults();
        var out = new java.util.ArrayList<Entry>();
        for (var e : sites.entrySet()) {
            out.add(new Entry(e.getValue(), builtin.containsKey(e.getKey()) ? Source.BUILTIN : Source.USER));
        }
        out.sort(java.util.Comparator.comparing(x -> x.spec().id()));
        return java.util.List.copyOf(out);
    }

    public Source sourceOf(String id) {
        return Sites.defaults().containsKey(id) ? Source.BUILTIN : Source.USER;
    }

    /**
     * 保存（新增或覆盖用户条目）。
     *
     * <p>持久化到 {@code config.json} 的 {@code websearch.sites}，**原子写**：
     * 半截 JSON 会让整张表在下次启动时退回内置 —— 用户会以为"我配的都丢了"。
     */
    public SiteSpec save(SiteSpec spec) {
        requireWritable();
        if (sourceOf(spec.id()) == Source.BUILTIN) {
            throw new IllegalArgumentException("内置站点 " + spec.id() + " 只读；要改请换个 id");
        }
        var user = currentUserSites();
        user.put(spec.id(), spec);
        persist(user);
        return spec;
    }

    /** 删除用户条目；内置条目拒绝（界面上也应置灰）。 */
    public void remove(String id) {
        requireWritable();
        if (sourceOf(id) == Source.BUILTIN) {
            throw new IllegalArgumentException("内置站点 " + id + " 只读，不能删除");
        }
        var user = currentUserSites();
        if (user.remove(id) == null) throw new IllegalArgumentException("没有这个用户站点：" + id);
        persist(user);
    }

    private void requireWritable() {
        if (homeDir == null) throw new IllegalStateException("该实例不可持久化（测试用构造器）");
    }

    /** 当前用户条目（= 合并表减去内置的）。 */
    private Map<String, SiteSpec> currentUserSites() {
        var builtin = Sites.defaults();
        var user = new LinkedHashMap<String, SiteSpec>();
        sites.forEach((k, v) -> { if (!builtin.containsKey(k)) user.put(k, v); });
        return user;
    }

    /**
     * 整段替换 {@code websearch.sites} 后落盘并重载。
     *
     * <p>只动这一节，其余配置（LLM key、端口、调度参数）原样保留 ——
     * 所以必须先读成功再写；读失败就拒绝写，见 {@link #readForWrite}。
     */
    private void persist(Map<String, SiteSpec> user) {
        Path file = homeDir.resolve(CONFIG_FILE);
        JsonObject root = readForWrite(file);
        JsonObject web = root.getObject("websearch");
        if (web == null) { web = JsonUtils.object(); root.put("websearch", web); }
        var sitesNode = JsonUtils.object();
        user.forEach((id, spec) -> sitesNode.put(id, toJson(spec)));
        web.put("sites", sitesNode);
        try {
            com.jujin.agent.storage.AtomicFile.writeString(file, JsonUtils.stringify(root));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("写入 config.json 失败：" + e.getMessage(), e);
        }
        this.sites = load(homeDir);
    }

    /**
     * 读现有配置用于改写。
     *
     * <p><b>读失败就拒绝写</b>：把一个解析不了的文件覆盖掉，等于替用户删掉整份配置
     * （LLM key、端口、调度参数全在里面）。宁可在界面上报错让人去看那个文件。
     */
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
