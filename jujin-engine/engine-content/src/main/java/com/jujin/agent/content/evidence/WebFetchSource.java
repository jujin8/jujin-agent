package com.jujin.agent.content.evidence;

import com.jujin.agent.content.fetch.FetchChannel;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.evidence.*;
import com.jujin.agent.runtime.evidence.*;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 抓一个页面（web）→ 一条证据。URL 来自 {@code structured.url} 或 {@code text}。 */
public final class WebFetchSource implements EvidenceSource {

    private final FetchChannel channel;

    @Inject
    public WebFetchSource(FetchChannel channel) { this.channel = channel; }

    @Override public String id() { return "web:fetch"; }
    @Override public SourceKind kind() { return SourceKind.WEB; }
    @Override public RetrievalMode mode() { return RetrievalMode.FETCH; }
    @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
    @Override public CostTier cost() { return CostTier.FREE; }
    @Override public Readiness readiness() { return Readiness.yes(); }

    @Override
    public EvidenceResult retrieve(EvidenceQuery query, EvidenceScope scope) {
        String url = query == null ? null
            : query.structured().getOrDefault("url", query.text());
        if (url == null || url.isBlank()) return EvidenceResult.empty("缺少 url");
        try {
            String account = scope == null ? null : scope.accountId();
            var r = channel.fetch(account, url, Duration.ofSeconds(30));
            if (r.status() >= 400) {
                return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE,
                    "抓取失败：HTTP " + r.status());
            }
            if (r.text() == null || r.text().isBlank()) {
                // 200 但没正文：不是"页面不存在"，是抓到了但抽不出东西
                return EvidenceResult.empty("正文为空（脚本渲染或反二进制内容）：" + r.url());
            }
            var e = new Evidence(id(), r.title(), r.url(), r.text(),
                null, Instant.now(), null, null, r.truncated(), null);
            return EvidenceResult.ok(List.of(e));
        } catch (IllegalArgumentException e) {
            return EvidenceResult.failed(EvidenceStatus.BLOCKED, "抓取被拒绝：" + e.getMessage());
        } catch (java.io.IOException e) {
            return EvidenceResult.failed(EvidenceStatus.TIMEOUT, "抓取失败（网络/超时）：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return EvidenceResult.failed(EvidenceStatus.TIMEOUT, "抓取被中断");
        }
    }
}
