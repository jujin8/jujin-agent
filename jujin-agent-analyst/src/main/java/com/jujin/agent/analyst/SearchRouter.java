package com.jujin.agent.analyst;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.model.NewsArticle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Search helper — fetches from the news source, deduplicates across
 * results, filters by freshness, and returns ranked results.
 */
public final class SearchRouter {

    private static final Logger LOG = LoggerFactory.getLogger(SearchRouter.class);

    private final NewsClient newsClient;
    @com.jujin.freeway.ioc.annotation.Inject
    public SearchRouter(NewsClient newsClient) {
        this.newsClient = newsClient;
    }

    /**
     * Route a search to the right source mix based on the analyst role,
     * then filter by freshness (default 7 days) and deduplicate.
     *
     * @param asOf 回测/历史模式下截止日期（asOf 前视防护：新鲜度窗口以 asOf 为基准，
     *             且只保留 date ≤ asOf 的新闻）；实时模式传 null
     */
    public SearchResult search(String query, String role, Market market, int maxDays, LocalDate asOf) {
        List<NewsArticle> allArticles = new ArrayList<>();
        // 当前所有角色统一走单一新闻源（多源路由已收敛为单源）
        fetchEastMoney(query, market, allArticles);

        // Deduplicate by title similarity
        List<NewsArticle> deduped = deduplicate(allArticles);
        // Filter by freshness（asOf 前视防护）
        List<NewsArticle> fresh = filterFresh(deduped, maxDays, asOf);
        // Truncate to top 10
        List<NewsArticle> top = fresh.size() > 10
            ? fresh.subList(0, 10) : fresh;

        LOG.debug("Search route={} query='{}' raw={} deduped={} fresh={} top={}",
            role, query, allArticles.size(), deduped.size(), fresh.size(), top.size());

        return new SearchResult(top, allArticles.size(), deduped.size(), fresh.size());
    }

    /** Result wrapper with dedup/freshness stats. */
    public record SearchResult(
        List<NewsArticle> articles, // top 10 fresh deduped
        int rawCount, int dedupedCount, int freshCount
    ) {}

    /** Format search results as structured text for LLM input. */
    public static String format(SearchResult result) {
        if (result == null || result.articles().isEmpty())
            return "暂无相关新闻。";
        var sb = new StringBuilder();
        sb.append("近期相关新闻 (时效范围: 最近7天):\n");
        int i = 1;
        for (var a : result.articles()) {
            sb.append(i++).append(". [").append(a.source()).append("] ");
            if (a.date() != null) sb.append(a.date()).append(" ");
            sb.append(a.title()).append("\n");
            if (a.summary() != null && !a.summary().isBlank())
                sb.append("   ").append(truncate(a.summary(), 200)).append("\n");
        }
        if (result.rawCount() > result.articles().size())
            sb.append("(共获取 ").append(result.rawCount()).append(" 条，去重后保留 ")
              .append(result.articles().size()).append(" 条)\n");
        return sb.toString();
    }

    // ── source fetchers ──────────────────────────────────────

    private void fetchEastMoney(String query, Market market,
                                 List<NewsArticle> out) {
        try {
            out.addAll(newsClient.search(query, market));
        } catch (Exception e) { /* best-effort */ }
    }

    // ── dedup + freshness ────────────────────────────────────

    private static List<NewsArticle> deduplicate(
            List<NewsArticle> articles) {
        var seen = new HashSet<String>();
        var result = new ArrayList<NewsArticle>();
        for (var a : articles) {
            // Dedup by normalized title (first 20 chars, no spaces)
            String key = (a.title() != null ? a.title() : "")
                .replaceAll("\\s+", "").replaceAll("<[^>]+>", "");
            if (key.length() > 20) key = key.substring(0, 20);
            if (seen.add(key)) result.add(a);
        }
        return result;
    }

    /**
     * 新鲜度过滤：窗口以 asOf（历史模式）或今天（实时）为基准；
     * 历史模式下同时丢弃 date > asOf 的文章（回测泄漏防护）。
     */
    private static List<NewsArticle> filterFresh(
            List<NewsArticle> articles, int maxDays, LocalDate asOf) {
        if (maxDays <= 0) return articles; // no filter
        LocalDate base = asOf != null ? asOf : LocalDate.now();
        LocalDate cutoff = base.minusDays(maxDays);
        return articles.stream()
            .filter(a -> a.date() == null || (!a.date().isBefore(cutoff) && !a.date().isAfter(base)))
            .collect(Collectors.toList());
    }

    private static String truncate(String s, int maxLen) {
        return s.length() > maxLen ? s.substring(0, maxLen) + "..." : s;
    }
}
