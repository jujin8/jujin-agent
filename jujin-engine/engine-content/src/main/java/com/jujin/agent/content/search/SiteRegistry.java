package com.jujin.agent.content.search;

import com.jujin.freeway.ioc.annotation.Inject;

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

    /** 来源：内置样例（只读） / 用户配置（可改）。 */
    public enum Source { BUILTIN, USER }

    /** 条目 = 配方 + 来源（界面要显示"这条能不能改"）。 */
    public record Entry(SiteSpec spec, Source source) {}

    private final SiteRepository repository;
    private volatile Map<String, SiteSpec> sites;

    @Inject
    public SiteRegistry(SiteRepository repository) {
        this.repository = repository;
        this.sites = merge(repository.loadUserSites());
    }

    /** 测试用：直接给一份只读表。 */
    public SiteRegistry(Map<String, SiteSpec> sites) {
        this.repository = null;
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
    public synchronized SiteSpec save(SiteSpec spec) {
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
    public synchronized void remove(String id) {
        requireWritable();
        if (sourceOf(id) == Source.BUILTIN) {
            throw new IllegalArgumentException("内置站点 " + id + " 只读，不能删除");
        }
        var user = currentUserSites();
        if (user.remove(id) == null) throw new IllegalArgumentException("没有这个用户站点：" + id);
        persist(user);
    }

    private void requireWritable() {
        if (repository == null) throw new IllegalStateException("该实例不可持久化（测试用构造器）");
    }

    /** 当前用户条目（= 合并表减去内置的）。 */
    private Map<String, SiteSpec> currentUserSites() {
        var builtin = Sites.defaults();
        var user = new LinkedHashMap<String, SiteSpec>();
        sites.forEach((k, v) -> { if (!builtin.containsKey(k)) user.put(k, v); });
        return user;
    }

    private synchronized void persist(Map<String, SiteSpec> user) {
        repository.saveUserSites(user);
        this.sites = merge(repository.loadUserSites());
    }

    private static Map<String, SiteSpec> merge(Map<String, SiteSpec> userSites) {
        var merged = new LinkedHashMap<>(Sites.defaults());
        if (userSites != null) merged.putAll(userSites);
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
