package com.jujin.agent.content.evidence;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.evidence.*;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 本地语料（local）→ 证据 —— **RAG 的落点**。
 *
 * <p>今天检索实现是关键字（{@link DocSearchStore}）；将来换向量只是换一个 Retriever，
 * 对外仍是 {@link RetrievalMode#KEYWORD} 换成 {@link RetrievalMode#VECTOR} 的实现，
 * 契约与调用方都不动。
 */
public final class LocalCorpusSource implements EvidenceSource {

    private final DocSearchStore search;

    @Inject
    public LocalCorpusSource(DocSearchStore search) { this.search = search; }

    @Override public String id() { return "local:docs"; }
    @Override public SourceKind kind() { return SourceKind.LOCAL; }
    @Override public RetrievalMode mode() { return RetrievalMode.KEYWORD; }
    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
    @Override public CostTier cost() { return CostTier.FREE; }
    @Override public Readiness readiness() { return Readiness.yes(); }

    @Override
    public EvidenceResult retrieve(EvidenceQuery query, EvidenceScope scope) {
        String text = query == null ? "" : query.text();
        if (text == null || text.isBlank()) return EvidenceResult.empty("查询词为空");
        int limit = query.limit() <= 0 ? 8 : query.limit();
        LocalDate to = scope == null ? null : scope.asOf();
        var r = search.search(text, limit, null, to, java.util.Set.of());
        if (r.failed()) return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE, r.note());
        if (r.hits().isEmpty()) return EvidenceResult.empty(r.note());
        Instant now = Instant.now();
        List<Evidence> items = r.hits().stream()
            .map(h -> new Evidence(id(), h.title(), h.uri(), h.snippet(),
                parseDate(h.publishedAt()), now, (double) h.score(), null, false, null))
            .toList();
        return EvidenceResult.ok(items);
    }

    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
