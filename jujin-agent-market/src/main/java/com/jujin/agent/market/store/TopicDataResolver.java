package com.jujin.agent.market.store;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * **按主题解析**数据（缓存优先，缺了才去抓）—— 分析管线的文本取数入口。
 *
 * <p>每次查询依次尝试：
 * <ol>
 *   <li>会话缓存 —— 本轮诊断已经解析过？直接返回</li>
 *   <li>持久缓存 —— 在且够新？返回</li>
 *   <li>经 {@link DataFeed} 实时抓取 → 落缓存 → 合并 → 返回</li>
 *   <li>都失败就返回本地陈旧数据（宁可旧，不要空）</li>
 * </ol>
 *
 * <h2>命名：为什么是 Resolver 而不是 Store</h2>
 * 它**不存数据**：真身是 {@link TopicCache}（持久）与会话内的 {@link DataSession}；
 * 也不"本地"：缓存没有时会走网络。它做的是把
 * {@link com.jujin.agent.market.spi.DataSpec}（要什么 + 要多新）
 * **解析成**可用的 {@code DataItem} 列表 —— 这正是 Resolver 的职责。
 *
 * <p>结构化读取（K 线/报价/身份）不走这里，走
 * {@link com.jujin.agent.market.gateway.MarketDataGateway}。
 *
 * <p>线程安全：每次查询的状态都在 {@link DataSession} 里；
 * 持久缓存各自处理并发访问。
 */
public final class TopicDataResolver {

    private static final Logger LOG = LoggerFactory.getLogger(TopicDataResolver.class);

    private final Map<DataTopic, TopicCache> topicCaches = new HashMap<>();
    private final DataFeed dataFeed;
    private final EventBus eventBus;

    @Inject
    public TopicDataResolver(List<TopicCache> topicCaches, DataFeed dataFeed, EventBus eventBus) {
        for (var tc : topicCaches) {
            for (var t : tc.topics()) this.topicCaches.put(t, tc);
        }
        this.dataFeed = dataFeed;
        this.eventBus = eventBus;
    }

    // ═══════════════════════════════════════════════════════════════
    // Search cache (TTL varies by investment style, cross-diagnosis)
    // ═══════════════════════════════════════════════════════════════

    private final Cache<String, String> searchCache = Caffeine.newBuilder()
        .maximumSize(10_000)
        // 风格感知 TTL：key 格式 code|investStyle|role|query|market，按第 2 段风格定过期
        .expireAfter(new com.github.benmanes.caffeine.cache.Expiry<String, String>() {
            @Override
            public long expireAfterCreate(String key, String value, long currentTime) {
                return TimeUnit.MINUTES.toNanos(searchStyleTtlMinutes(key));
            }

            @Override
            public long expireAfterUpdate(String key, String value, long currentTime, long currentDuration) {
                return currentDuration;
            }

            @Override
            public long expireAfterRead(String key, String value, long currentTime, long currentDuration) {
                return currentDuration;
            }
        })
        .recordStats()
        .build();

    /** 从缓存 key 解析风格 TTL（momentum 10 / quant 8 / garp 20 / value 30，默认 10）。 */
    private static long searchStyleTtlMinutes(String key) {
        if (key == null) return 10;
        int first = key.indexOf('|');
        if (first < 0) return 10;
        int second = key.indexOf('|', first + 1);
        if (second < 0) return 10;
        String style = key.substring(first + 1, second);
        return switch (style) {
            case "momentum" -> 10;
            case "quant" -> 8;
            case "garp" -> 20;
            case "value" -> 30;
            default -> 10;
        };
    }

    // ═══════════════════════════════════════════════════════════════
    // 短 TTL 实时缓存 — 无持久缓存的 topic（QUOTE/SENTIMENT/SIGNALS/INDUSTRY…）
    // ═══════════════════════════════════════════════════════════════

    /**
     * Live collect 结果缓存：同一股票在批量诊断窗口内多次请求只采集一次。
     * TTL 按 freshness 分档：REALTIME 30s / INTRADAY 5min / 其余 30min。
     */
    private final Cache<String, List<DataItem>> liveCache = Caffeine.newBuilder()
        .maximumSize(20_000)
        .expireAfter(new com.github.benmanes.caffeine.cache.Expiry<String, List<DataItem>>() {
            @Override
            public long expireAfterCreate(String key, List<DataItem> value, long currentTime) {
                return TimeUnit.SECONDS.toNanos(liveTtlSeconds(key));
            }

            @Override
            public long expireAfterUpdate(String key, List<DataItem> value, long currentTime, long currentDuration) {
                return currentDuration;
            }

            @Override
            public long expireAfterRead(String key, List<DataItem> value, long currentTime, long currentDuration) {
                return currentDuration;
            }
        })
        .build();

    /** key 格式 topic|code|market|freshness，按 freshness 定 TTL（秒）。 */
    private static long liveTtlSeconds(String key) {
        if (key == null) return 1800;
        int last = key.lastIndexOf('|');
        if (last < 0) return 1800;
        String freshness = key.substring(last + 1);
        return switch (freshness) {
            case "REALTIME" -> 30;
            case "INTRADAY" -> 300;
            default -> 1800;
        };
    }

    private static String liveKey(DataSession session, DataTopic topic, DataSpec.Freshness freshness) {
        return topic.name() + "|" + session.code() + "|" + session.market() + "|" + freshness;
    }

    /**
     * Look up a cached search result. Returns null if not found or expired.
     * Key format: {@code code|investStyle|role|query|market[|asOf]}
     * asOf 非空（回测模式）时入键 — 防止实时搜索结果泄漏给历史日期。
     */
    public String querySearchCache(String code, String investStyle, String role,
                                   String query, Market market, LocalDate asOf) {
        var key = searchKey(code, investStyle, role, query, market, asOf);
        var result = searchCache.getIfPresent(key);
        if (result != null) {
            eventBus.publish(new MetricEvent.CacheHit("search", key));
        } else {
            eventBus.publish(new MetricEvent.CacheMiss("search", key));
        }
        return result;
    }

    /**
     * Store a search result in cache with a style-specific TTL.
     * @param ttlMinutes TTL hint in minutes — actual expiry is derived from the
     *                   style segment of the key (momentum 10 / quant 8 / garp 20 / value 30).
     */
    public void putSearchCache(String code, String investStyle, String role,
                               String query, Market market, LocalDate asOf,
                               String result, int ttlMinutes) {
        searchCache.put(searchKey(code, investStyle, role, query, market, asOf), result);
    }

    private static String searchKey(String code, String investStyle, String role,
                                    String query, Market market, LocalDate asOf) {
        return code + "|" + investStyle + "|" + role + "|" + query + "|" + market
            + (asOf != null ? "|" + asOf : "");
    }


    // ═══════════════════════════════════════════════════════════════

    /** Create a new per-diagnosis session. */
    public DataSession newSession(String code, Market market, LocalDate asOfDate) {
        return new DataSession(code, market, asOfDate);
    }

    /**
     * Resolve a single DataSpec — the primary method analysts call.
     * Returns DataItems from cache or live fetch, respecting the spec's
     * freshness and minItems requirements.
     */
    public List<DataItem> query(DataSession session, DataSpec spec) {
        // 1. Session cache hit?
        var cached = session.getResolved(spec.topic());
        if (cached != null) {
            eventBus.publish(new MetricEvent.CacheHit("session", spec.topic().name()));
            return cached;
        }

        // 2. Try persistent cache (TopicCache SPI — 无实现则视为无缓存)
        var cache = topicCaches.get(spec.topic());
        var local = cache != null ? cache.load(session, spec.topic()) : List.<DataItem>of();
        if (!local.isEmpty() && (cache == null || cache.isFresh(session, spec, local))) {
            eventBus.publish(new MetricEvent.CacheHit("persistent", spec.topic().name()));
            session.recordResolved(spec.topic(), local);
            return local;
        }

        // 2.5 短 TTL 内存缓存（无持久缓存的 topic：QUOTE/SENTIMENT/SIGNALS/INDUSTRY…）
        // 回测模式（asOfDate）禁用 — 实时结果会泄漏未来数据
        if (spec.allowFetch() && session.asOfDate() == null) {
            var live = liveCache.getIfPresent(liveKey(session, spec.topic(), spec.freshness()));
            if (live != null) {
                eventBus.publish(new MetricEvent.CacheHit("live", spec.topic().name()));
                session.recordResolved(spec.topic(), live);
                return live;
            }
        }

        eventBus.publish(new MetricEvent.CacheMiss("persistent", spec.topic().name()));

        // 3. Not fresh or missing — fetch live if allowed。
        // 回测模式（asOfDate 非空）禁止 live fetch：19 个适配器中仅 DbKLineAdapter
        // 覆写了 4 参 fetch 做 asOf 防护，其余走默认实现返回"今天"的实时数据 —
        // 缓存未命中时会把未来数据混入历史重放（防泄漏修复的补洞）。
        if (spec.allowFetch() && session.asOfDate() == null) {
            try {
                DataItem fetched = dataFeed.collect(spec.topic(), session.code(),
                    session.market(), session.asOfDate());
                if (fetched != null && !fetched.content().isBlank()) {
                    List<DataItem> merged = merge(local, List.of(fetched));
                    session.recordResolved(spec.topic(), merged);
                    if (cache != null) cache.persist(session, merged);
                    if (session.asOfDate() == null)
                        liveCache.put(liveKey(session, spec.topic(), spec.freshness()), merged);
                    return merged;
                }
            } catch (Exception e) {
                LOG.warn("Live fetch failed for {} {}: {}", spec.topic(), session.code(), e.getMessage());
            }
        }

        // 4. Fallback: return whatever local had, even if stale
        if (!local.isEmpty()) {
            session.recordResolved(spec.topic(), local);
        }
        return local;
    }

    // ── 缓存合并 ─────────────────────────────────────────────

    private static List<DataItem> merge(List<DataItem> local, List<DataItem> fetched) {
        if (local.isEmpty()) return fetched;
        if (fetched.isEmpty()) return local;
        // Prefer fetched items when content differs (they're fresher)
        var result = new ArrayList<>(fetched);
        for (var item : local) {
            boolean alreadyPresent = result.stream()
                .anyMatch(f -> f.source().equals(item.source()));
            if (!alreadyPresent) result.add(item);
        }
        return result;
    }
}
