package com.jujin.agent.market.evidence;

import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.*;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 行情/财务/新闻等**结构化数据**（local）→ 证据。
 *
 * <p>为什么算 LOCAL：`TopicDataResolver` 命中缓存时数据本来就在本机；没命中才会走网络补。
 * 对上层来说它是"我们自己的库"，新鲜度由 {@link DataSpec.Freshness} 表达，不由"web/local"决定。
 *
 * <p>查询用结构化参数（{@code code} / {@code topic} / {@code freshness}），不是关键词 ——
 * 这是与 `local:docs`（关键词检索语料）的关键区别，两者不能合并成"一个本地源"。
 */
public final class MarketDataSource implements EvidenceSource {

    /** 真正执行查询的那一步：生产走 TopicDataResolver，测试可替换（不联网、不建库）。 */
    @FunctionalInterface
    interface TopicQuery {
        List<DataItem> query(String code, Market market, LocalDate asOf, DataSpec spec);
    }

    private final TopicQuery query;

    @Inject
    public MarketDataSource(TopicDataResolver resolver) {
        this.query = (code, market, asOf, spec) ->
            resolver.query(resolver.newSession(code, market, asOf), spec);
    }

    /** 测试用：直接给查询实现。 */
    MarketDataSource(TopicQuery query) {
        this.query = query;
    }

    @Override public String id() { return "market:data"; }
    @Override public SourceKind kind() { return SourceKind.LOCAL; }
    @Override public RetrievalMode mode() { return RetrievalMode.STRUCTURED; }
    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
    @Override public CostTier cost() { return CostTier.FREE; }
    @Override public Readiness readiness() { return Readiness.yes(); }

    @Override
    public EvidenceResult retrieve(EvidenceQuery q, EvidenceScope scope) {
        String code = q == null ? null : q.structured().get("code");
        String topicName = q == null ? null : q.structured().get("topic");
        if (code == null || code.isBlank()) return EvidenceResult.empty("缺少 code");
        if (topicName == null || topicName.isBlank()) return EvidenceResult.empty("缺少 topic");

        DataTopic topic;
        try {
            topic = DataTopic.valueOf(topicName.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return EvidenceResult.empty("未知 topic：" + topicName);
        }
        DataSpec spec;
        try {
            spec = new DataSpec(topic,
                DataSpec.Freshness.valueOf(opt(q, "freshness", "DAILY")),
                parseInt(opt(q, "minItems", "0")),
                Boolean.parseBoolean(opt(q, "allowFetch", "true")));
        } catch (IllegalArgumentException e) {
            return EvidenceResult.empty("数据规格不合法：" + e.getMessage());
        }

        Market market = scope == null ? null : scope.market();
        LocalDate asOf = scope == null ? null : scope.asOf();
        List<DataItem> items;
        try {
            items = query.query(code, market, asOf, spec);
        } catch (RuntimeException e) {
            return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE,
                "取数失败（" + topic + "）：" + e.getMessage());
        }
        if (items == null || items.isEmpty()) {
            return EvidenceResult.empty("本地没有 " + topic + " 数据（可能还没采集）");
        }
        Instant now = Instant.now();
        List<Evidence> out = items.stream().map(it -> new Evidence(
                id(),
                code + " " + topic + "（" + it.source() + "）",
                "market:" + topic + ":" + code + ":" + it.source(),
                truncate(it.content(), 2000),
                it.timestamp() == null ? null : LocalDate.ofInstant(it.timestamp(), ZoneOffset.UTC),
                now, null, "cred:" + it.credibility(), false,
                it.subCategory()))
            .toList();
        return EvidenceResult.ok(out);
    }

    private static String opt(EvidenceQuery q, String key, String def) {
        String v = q.structured().get(key);
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
