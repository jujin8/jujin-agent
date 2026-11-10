package com.jujin.agent.content.search;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 内置的站点抓取配方 —— **让"去某站搜某词"变成一次调用**。
 *
 * <p>模板只放查询入口（稳定且公开），不放结果解析规则：解析 HTML 是脆的，
 * 一旦站点改版就会静默给出错数据。这里只负责把"站点 + 参数"变成 URL，
 * 抓回来之后仍走 {@code WebFetcher} 的正文抽取，模型自己判断够不够。
 *
 * <p>参数名各站不同（{@code wd} / {@code q} / {@code keyword}），所以按站点声明，
 * 拼错会直接报错而不是 404 —— 后者会让模型以为"这个站没有这条信息"。
 */
public final class Sites {

    private static final Map<String, SiteSpec> DEFAULT = build();

    /** 内置样例（仅作起步，配置里同 id 会被覆盖）。 */
    public static Map<String, SiteSpec> defaults() { return DEFAULT; }


    private Sites() {}

    private static Map<String, SiteSpec> build() {
        var m = new LinkedHashMap<String, SiteSpec>();
        // 2026-11-10 实测（真实网络、同一查询词）：
        //   bing       200 / 1.4k 正文 / 内含真实结果  ← 保留
        //   baidu      200 但命中"百度安全验证"反爬页（21 字）  ← 撤掉
        //   eastmoney  200 但只是 JS 外壳（491 字全是导航）      ← 撤掉
        // 内置样例的准入标准就是这一条：**抓一次能拿到正文**。
        // 留着一个跑不通的样例，比不提供更坏 —— 它会让"配了却没用"变成默认体验。
        m.put("bing", new SiteSpec("bing", "Bing",
            "https://www.bing.com/search?q={q}", Set.of("q")));
        return Map.copyOf(m);
    }

    public static Optional<SiteSpec> find(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(DEFAULT.get(id.trim().toLowerCase(java.util.Locale.ROOT)));
    }

    public static List<String> ids() {
        return List.copyOf(DEFAULT.keySet());
    }
}
