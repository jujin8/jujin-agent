package com.jujin.agent.market.evidence;

import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.*;
import com.jujin.agent.runtime.evidence.*;
import com.jujin.agent.storage.model.NewsArticle;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 财经新闻（web）→ 证据 —— **免费、恒定可用**的那条搜索路。
 *
 * <h2>与 {@code web:search} 的分工</h2>
 * 两者同为 {@code WEB/KEYWORD}，但后端与保证不同：
 * <ul>
 *   <li>{@code web:search}：通用搜索引擎，覆盖面广，**要凭据（付费）**，日期不一定有；</li>
 *   <li>{@code news:finance}：东方财富（A 股）/ 雅虎 RSS（美港股）财经新闻，**免费、总是可用**，
 *       每条都带日期与来源，但没有任意网页。</li>
 * </ul>
 * 所以它们不是重复的两个源，而是"通用"与"财经专用且免费"两层：`web_search` 在 provider
 * 未配置时会先落到这里、再落到抓搜索页 —— 免费且结构化的排在抓页面之前。
 */
public final class NewsSource implements EvidenceSource {

    /** 取新闻的那一步：生产走 NewsClient，测试可替换（不联网）。 */
    @FunctionalInterface
    interface NewsLookup {
        List<NewsArticle> search(String query, Market market, LocalDate from, LocalDate to);
    }

    private final NewsLookup lookup;

    @Inject
    public NewsSource(NewsClient news) {
        this.lookup = news::search;
    }

    /** 测试用。 */
    NewsSource(NewsLookup lookup) {
        this.lookup = lookup;
    }

    @Override public String id() { return "news:finance"; }
    @Override public SourceKind kind() { return SourceKind.WEB; }
    @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
    @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
    @Override public CostTier cost() { return CostTier.FREE; }
    @Override public Readiness readiness() { return Readiness.yes(); }

    @Override
    public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope scope) {
        String text = q == null ? "" : q.text();
        if (text == null || text.isBlank()) return EvidenceResult.empty("查询词为空");
        Market market = scope == null ? null : scope.market();
        if (market == null) market = Market.CN;
        LocalDate asOf = scope == null ? null : scope.asOf();
        try {
            // 历史/回测模式只取 asOf 之前的新闻（前视防护在网关还会再拦一次）
            var articles = lookup.search(text, market, null, asOf);
            if (articles == null || articles.isEmpty()) {
                return EvidenceResult.empty("财经新闻源没有命中（这不代表网上没有）");
            }
            int limit = q.limit() <= 0 ? 8 : Math.min(q.limit(), 10);
            Instant now = Instant.now();
            List<Evidence> items = articles.stream().limit(limit)
                .map(a -> new Evidence(id(), a.title(), a.url(), a.summary(), a.date(), now,
                    null, a.source(), false, null))
                .toList();
            return EvidenceResult.ok(items);
        } catch (RuntimeException e) {
            return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE,
                "新闻源取数失败：" + e.getMessage());
        }
    }
}
