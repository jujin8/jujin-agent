package com.jujin.agent.content.search;

/**
 * 一次外部检索的请求。
 *
 * @param term  查询词（必填，非空）
 * @param count 期望条数（provider 可少给，但不会多给）
 * @param site  限定站点（可空）：给了就只要该站的结果 —— 这是"用搜索引擎代替爬虫"时最常用的一招
 */
public record SearchQuery(String term, int count, String site) {

    public static final int DEFAULT_COUNT = 8;
    public static final int MAX_COUNT = 20;

    public SearchQuery {
        if (term == null || term.isBlank()) throw new IllegalArgumentException("查询词不得为空");
        term = term.trim();
        count = Math.max(1, Math.min(count <= 0 ? DEFAULT_COUNT : count, MAX_COUNT));
        site = site == null || site.isBlank() ? null : site.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static SearchQuery of(String term) {
        return new SearchQuery(term, DEFAULT_COUNT, null);
    }

    public static SearchQuery of(String term, int count, String site) {
        return new SearchQuery(term, count, site);
    }

    /** provider 实际发出的查询词：给了站点就拼上 {@code site:}（Tavily/Brave 都认）。 */
    public String effectiveTerm() {
        return site == null ? term : term + " site:" + site;
    }
}
