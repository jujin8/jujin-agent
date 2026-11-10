package com.jujin.agent.market.store;

import com.jujin.agent.storage.Freshness;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本地持久缓存 SPI — TopicDataResolver 的 cache-or-fetch 读取侧抽象。
 *
 * <p>与 {@link com.jujin.agent.market.spi.SourceAdapter}（采集侧）对称：每类持久缓存
 * （K 线文件 / 新闻 JSONL / 基本面 H2 / 资金流 JSONL…）实现本接口并在 DataModule
 * 注册，TopicDataResolver 按 {@link #topics()} 自动分发 — 新增缓存/topic 无需改主流程。
 *
 * <p>实现类放 {@code com.jujin.agent.market.store} 包（与 {@link DataSession} 同包，
 * 可访问其包级可见的 resolved 状态）。
 */
public interface TopicCache {

    /** 本缓存覆盖的 topic（一个实现可覆盖多个，如 K 线的日/周/月）。 */
    Set<DataTopic> topics();

    /** 从本地缓存加载数据（无数据返回 empty list，不触发 live fetch）。 */
    List<DataItem> load(DataSession session, DataTopic topic);

    /**
     * 新鲜度判定：true = 缓存数据可直接用；false = 触发 live fetch（或回退）。
     * 默认基于装载时间戳（DataItem.timestamp）对比 {@link #AGE_LIMITS}；
     * K 线等以"最后一条数据日期"判定的缓存应覆写。
     *
     * <p>回测/历史模式（asOfDate 非空）：asOf 过滤的缓存数据直接可用，
     * 绝不触发 live fetch — 网络适配器无 asOfDate 防护，实时数据混入历史
     * 诊断即未来数据泄漏（KlineTopicCache 也按同一原则覆写）。
     */
    default boolean isFresh(DataSession session, DataSpec spec, List<DataItem> local) {
        if (local.isEmpty()) return false;
        if (session.asOfDate() != null) return true;
        if (spec.minItems() > 0 && local.size() < spec.minItems()) return false;
        var resolvedAt = session.getResolvedAt(spec.topic());
        if (resolvedAt == null) {
            resolvedAt = local.stream()
                .map(DataItem::timestamp)
                .max(Comparator.naturalOrder())
                .orElse(Instant.EPOCH);
        }
        var limit = AGE_LIMITS.getOrDefault(spec.freshness(), Duration.ofDays(1));
        return Duration.between(resolvedAt, Instant.now()).compareTo(limit) <= 0;
    }

    /** live fetch 成功后可选落盘（默认不落盘 — 持久化由适配器侧承担）。 */
    default void persist(DataSession session, List<DataItem> fetched) {}

    /** Freshness enum → Duration 映射（单一调节点，与 SPI 默认判定共享）。 */
    Map<DataSpec.Freshness, Duration> AGE_LIMITS = Map.of(
        DataSpec.Freshness.REALTIME,     Duration.ofSeconds(30),
        DataSpec.Freshness.INTRADAY,     Duration.ofHours(1),
        DataSpec.Freshness.DAILY,        Duration.ofDays(1),
        DataSpec.Freshness.NEWS_CYCLE,   Duration.ofDays(7),
        DataSpec.Freshness.FUNDAMENTAL,  Duration.ofDays(30),
        DataSpec.Freshness.STABLE,       Duration.ofDays(90)
    );
}
