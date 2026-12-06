package com.jujin.agent.content.evidence;

import com.jujin.agent.content.search.SearchQuery;
import com.jujin.agent.content.search.SearchResult;
import com.jujin.agent.content.search.WebSearch;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.evidence.*;
import com.jujin.agent.runtime.evidence.*;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 外部搜索（web）→ 证据。包住 {@link WebSearch}，不换它的行为。
 *
 * <p>失败分类就在这里落地：provider 是 {@code none} → 未配置；note 里带鉴权/限流 → 对应状态。
 * 关键词匹配不算优雅，但比"全都算失败"强 —— 模型据此决定"换源"还是"稍后再试"。
 */
public final class WebSearchSource implements EvidenceSource {

    private final WebSearch search;

    @Inject
    public WebSearchSource(WebSearch search) { this.search = search; }

    @Override public String id() { return "web:search"; }
    @Override public SourceKind kind() { return SourceKind.WEB; }
    @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
    @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
    @Override public CostTier cost() { return CostTier.FREE; }

    @Override
    public Readiness readiness() { return readiness(null); }

    /** 按账户判断：账户自己的搜索 key 也算就绪。 */
    @Override
    public Readiness readiness(EvidenceScope scope) {
        String account = scope == null ? null : scope.accountId();
        return search.ready(account) ? Readiness.yes()
            : Readiness.no("外部搜索未就绪：没有可用的搜索密钥（WEBSEARCH_API_KEY）");
    }

    @Override
    public EvidenceResult retrieve(EvidenceQuery query, EvidenceScope scope) {
        String text = query == null ? "" : query.text();
        if (text == null || text.isBlank()) return EvidenceResult.empty("查询词为空");
        int limit = query.limit() <= 0 ? SearchQuery.DEFAULT_COUNT : query.limit();
        String account = scope == null ? null : scope.accountId();
        var r = search.search(SearchQuery.of(text, limit, query.structured().get("site")), account);
        if (r.failed()) return EvidenceResult.failed(classify(r), r.note());
        Instant now = Instant.now();
        List<Evidence> items = r.hits().stream()
            .map(h -> new Evidence(id(), h.title(), h.url(), h.snippet(),
                h.publishedAt() == null ? null
                    : LocalDate.ofInstant(h.publishedAt(), ZoneOffset.UTC),
                now, h.score(), r.provider(), false, null))
            .toList();
        return EvidenceResult.ok(items);
    }

    private static EvidenceStatus classify(SearchResult r) {
        String note = r.note() == null ? "" : r.note().toLowerCase(java.util.Locale.ROOT);
        if ("none".equals(r.provider()) || note.contains("未配置")) return EvidenceStatus.NOT_CONFIGURED;
        if (note.contains("鉴权") || note.contains("401") || note.contains("403")) return EvidenceStatus.AUTH;
        if (note.contains("限流") || note.contains("429") || note.contains("配额")) return EvidenceStatus.RATE_LIMIT;
        if (note.contains("超时") || note.contains("中断") || note.contains("请求失败")) return EvidenceStatus.TIMEOUT;
        return EvidenceStatus.BAD_RESPONSE;
    }
}
