package com.jujin.agent.assess.analyst;

import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.market.store.TopicDataResolver;

import java.time.LocalDate;

/** Search-first model: pre-enrich context, then single chatStructured call. */
final class Tools {

    private Tools() {}

    /**
     * Pre-search with role-specific queries, enrich the analysis context.
     * Results cached per investStyle with style-specific TTL.
     *
     * @param store       TopicDataResolver for search cache access
     * @param code        stock code for cache key
     * @param investStyle investment style for cache partitioning
     * @param ttlMinutes  cache TTL in minutes (use InvestStyleProfile.searchCacheTtlMinutes())
     */
    static String preSearch(TopicDataResolver store, String code, String investStyle, int ttlMinutes,
                            SearchRouter router, String role, String stockName,
                            String query1, String query2, Market market, LocalDate asOf) {
        var sb = new StringBuilder();
        sb.append("=== 定向搜索信息 (多源/去重/7天内) ===\n");
        if (query1 != null && !query1.isBlank()) {
            sb.append(searchOrCache(store, code, investStyle, ttlMinutes,
                router, role, stockName, query1, market, asOf));
        }
        if (query2 != null && !query2.isBlank()) {
            sb.append("\n---\n");
            sb.append(searchOrCache(store, code, investStyle, ttlMinutes,
                router, role, stockName, query2, market, asOf));
        }
        return sb.toString();
    }

    private static String searchOrCache(TopicDataResolver store, String code, String investStyle,
                                        int ttlMinutes, SearchRouter router, String role,
                                        String stockName, String query, Market market, LocalDate asOf) {
        if (store != null && investStyle != null) {
            var cached = store.querySearchCache(code, investStyle, role, query, market, asOf);
            if (cached != null) return cached;
        }
        var r = router.search(stockName + " " + query, role, market, 7, asOf);
        var formatted = SearchRouter.format(r);
        if (store != null && investStyle != null) {
            store.putSearchCache(code, investStyle, role, query, market, asOf, formatted, ttlMinutes);
        }
        return formatted;
    }
}
