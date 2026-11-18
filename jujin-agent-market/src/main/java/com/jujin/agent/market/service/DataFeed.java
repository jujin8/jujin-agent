package com.jujin.agent.market.service;

import com.jujin.agent.market.client.TopicNormalizer;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.time.LocalDate;

/**
 * Multi-source data feed backed by contributed {@link SourceAdapter}s.
 *
 * <p>Features:
 * <ul>
 *   <li><b>Parallel collect</b> — runs ALL matching adapters concurrently, merges by credibility</li>
 *   <li><b>Failover chain</b> — {@link #fetch} tries adapters in priority order, returns first hit</li>
 *   <li><b>Health-aware routing</b> — adapters with consecutive failures are auto-disabled;
 *       periodically re-enabled for recovery checks</li>
 * </ul>
 */
public final class DataFeed {

    private static final Logger LOG = LoggerFactory.getLogger(DataFeed.class);

    /** Consecutive failures before an adapter is auto-disabled. */
    private static final int FAILURE_THRESHOLD = 3;

    /** How often to re-enable disabled adapters for a recovery probe. */
    private static final Duration RECOVERY_INTERVAL = Duration.ofMinutes(5);

    /** 单次 collect 的总 deadline — 所有适配器并行等待，超过即取消未完成者。 */
    private static final Duration COLLECT_DEADLINE = Duration.ofSeconds(35);

    /** 健康探测会真实请求上游；缓存短期结果，避免每个页面挂载都等十几秒。 */
    private static final Duration HEALTH_CACHE_TTL = Duration.ofSeconds(30);

    /**
     * 健康探测用股票代码 — CN 龙头（贵州茅台），三市场适配器中仅 CN 适配器
     * 对其有数据；US/HK 适配器按 Market 过滤不会命中，故单代码可覆盖全部 topic。
     */
    private static final String HEALTH_PROBE_CODE = "600519";

    private final List<SourceAdapter> adapters;
    /** Adapter names disabled by health tracker. */
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, FailureRecord> failures = new ConcurrentHashMap<>();
    private final ScheduledExecutorService recoveryScheduler;
    private final Object healthCacheLock = new Object();
    private volatile HealthCache healthCache;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataFeed(List<SourceAdapter> adapters) {
        this.adapters = List.copyOf(adapters);
        this.recoveryScheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("datafeed-recovery").factory());
        this.recoveryScheduler.scheduleAtFixedRate(
            this::recoverAdapters, 1, RECOVERY_INTERVAL.toMinutes(), TimeUnit.MINUTES);
    }

    // ═══════════════════════════════════════════════════════════════
    // Health-aware adapter routing
    // ═══════════════════════════════════════════════════════════════

    private record FailureRecord(int count, Instant lastFailure) {}

    /** Called after each adapter failure. Disables adapter if threshold exceeded. */
    void recordFailure(SourceAdapter adapter) {
        String name = adapter.name();
        FailureRecord rec = failures.merge(name,
            new FailureRecord(1, Instant.now()),
            (old, __) -> new FailureRecord(old.count() + 1, Instant.now()));
        if (rec.count() >= FAILURE_THRESHOLD && !disabled.contains(name)) {
            disabled.add(name);
            LOG.warn("Adapter [{}] disabled after {} consecutive failures (last: {})",
                name, rec.count(), rec.lastFailure());
        }
    }

    /** Called after each successful adapter fetch. Resets failure count. */
    void recordSuccess(SourceAdapter adapter) {
        String name = adapter.name();
        FailureRecord prev = failures.remove(name);
        if (prev != null) {
            LOG.info("Adapter [{}] recovered after {} failures", name, prev.count());
        }
    }

    /** Periodically re-enable disabled adapters to probe recovery. */
    void recoverAdapters() {
        for (var a : adapters) {
            if (disabled.contains(a.name())) {
                disabled.remove(a.name());
                LOG.info("Adapter [{}] re-enabled for recovery probe", a.name());
            }
        }
    }

    /** Get a snapshot of adapter health for diagnostics. */
    public Map<String, Object> adapterHealth() {
        var result = new LinkedHashMap<String, Object>();
        for (var a : adapters) {
            var m = new LinkedHashMap<String, Object>();
            m.put("enabled", !disabled.contains(a.name()));
            m.put("topics", a.topics().stream().map(Enum::name).toList());
            m.put("markets", a.markets().stream().map(Enum::name).toList());
            FailureRecord rec = failures.get(a.name());
            if (rec != null) {
                m.put("failures", rec.count());
                m.put("lastFailure", rec.lastFailure().toString());
            } else {
                m.put("failures", 0);
            }
            result.put(a.name(), m);
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // Data collection
    // ═══════════════════════════════════════════════════════════════

    /** 获取模式 — 两种消费语义的显式选择。 */
    public enum Mode {
        /** 并行采集所有匹配适配器，按可信度合并为单条（LLM/分析师消费）。 */
        MERGE,
        /** 按注册优先级串行尝试，返回首个非空结果（快速单源消费）。 */
        FIRST_HIT
    }

    /** Collect live data — same as collect(topic, code, market, null). */
    public DataItem collect(DataTopic topic, String code, Market market) {
        return collect(topic, code, market, null);
    }

    /** 统一获取入口 — 模式由调用方显式声明（MERGE 给分析师，FIRST_HIT 给快速单源需求）。 */
    public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                LocalDate asOfDate, Mode mode) {
        return switch (mode) {
            case MERGE -> {
                var merged = collectAll(topic, code, market, asOfDate);
                yield merged == null ? List.of() : List.of(merged);
            }
            case FIRST_HIT -> fetchFirstHit(topic, code, market, asOfDate, Set.of());
        };
    }

    /** MERGE：从 ALL matching (enabled) adapters 并行收集，按可信度合并。 */
    public DataItem collect(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var merged = collectAll(topic, code, market, asOfDate);
        return merged != null ? merged : TopicNormalizer.normalize(topic, List.of());
    }

    private DataItem collectAll(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var candidates = adapters.stream()
            .filter(a -> !disabled.contains(a.name()) && a.topics().contains(topic) && a.markets().contains(market))
            .toList();
        if (candidates.isEmpty()) return null;

        var allItems = new ArrayList<DataItem>();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<List<DataItem>>>();
            for (var a : candidates) {
                futures.add(exec.submit(() -> {
                    try {
                        var items = a.fetch(topic, code, market, asOfDate);
                        recordSuccess(a);
                        return items;
                    } catch (Exception e) {
                        recordFailure(a);
                        LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
                        return List.<DataItem>of();
                    }
                }));
            }
            // 并行等待 + 统一 deadline：已完成的直接收，未完成且超时的取消（虚拟线程不空转）
            long deadline = System.nanoTime() + COLLECT_DEADLINE.toNanos();
            for (var f : futures) {
                long remain = deadline - System.nanoTime();
                if (remain <= 0) {
                    f.cancel(true);
                    continue;
                }
                try {
                    var items = f.get(remain, TimeUnit.NANOSECONDS);
                    if (items != null) allItems.addAll(items);
                } catch (TimeoutException e) {
                    f.cancel(true);
                } catch (java.util.concurrent.ExecutionException e) {
                    // 适配器内部异常已在任务内捕获记录
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    for (var ff : futures) ff.cancel(true);
                    break;
                }
            }
        }
        return TopicNormalizer.normalize(topic, allItems);
    }

    /**
     * FIRST_HIT：按注册优先级串行尝试，返回首个非空结果（failover chain）。
     * 自动跳过健康追踪禁用的适配器。等价于 {@code fetch(topic, code, market, null, Mode.FIRST_HIT)}。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        return fetchFirstHit(topic, code, market, null, Set.of());
    }

    /**
     * FIRST_HIT + 适配器排除集 — 回填等需要"强制走网络源"的场景使用。
     * 例如 K 线回填必须排除本地缓存适配器 {@code db-kline}，否则只要本地有窗口内
     * 数据链就停在缓存，网络刷新永远不执行（历史缺陷：回填永不刷新陈旧数据）。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market, Set<String> skipAdapters) {
        return fetchFirstHit(topic, code, market, null, skipAdapters != null ? skipAdapters : Set.of());
    }

    private List<DataItem> fetchFirstHit(DataTopic topic, String code, Market market,
                                         LocalDate asOfDate, Set<String> skipAdapters) {
        List<String> errors = new ArrayList<>();
        for (var a : adapters) {
            if (disabled.contains(a.name()) || skipAdapters.contains(a.name())
                    || !a.topics().contains(topic) || !a.markets().contains(market))
                continue;
            try {
                var items = a.fetch(topic, code, market, asOfDate);
                if (!items.isEmpty()) {
                    recordSuccess(a);
                    LOG.debug("{} → {} items for {}@{}", a.name(), items.size(), code, market);
                    return items;
                }
            } catch (Exception e) {
                recordFailure(a);
                errors.add(a.name() + ": " + e.getMessage());
                LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            LOG.warn("All adapters failed for {}@{}: {}", code, market, errors);
        }
        return List.of();
    }

    public Map<DataTopic, List<DataItem>> fetchBatch(Set<DataTopic> topics, String code, Market market) {
        var results = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var topic : topics) results.put(topic, fetch(topic, code, market));
        return results;
    }


    // ═══════════════════════════════════════════════════════════════
    // Health check
    // ═══════════════════════════════════════════════════════════════

    /**
     * Health check — two-tier:
     * <ol>
     *   <li>Is at least one (enabled) adapter registered for this topic?</li>
     *   <li>Did the probe fetch return data?</li>
     * </ol>
     *
     * <p>探测会真正请求上游；结果短期缓存，避免前端每次挂载都等待十几秒。
     * 缓存是有意的最终一致性：适配器刚恢复/刚失效时最多延迟 {@link #HEALTH_CACHE_TTL}。
     */
    public Map<String, Object> healthCheck() {
        long now = System.nanoTime();
        var cached = healthCache;
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached.result();
        }
        synchronized (healthCacheLock) {
            now = System.nanoTime();
            cached = healthCache;
            if (cached != null && now < cached.expiresAtNanos()) {
                return cached.result();
            }
            var result = probeHealth();
            var snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(result));
            // TTL 从探测完成时起算，否则一次 14 秒的探测会立刻吃掉半个缓存窗口。
            healthCache = new HealthCache(snapshot, System.nanoTime() + HEALTH_CACHE_TTL.toNanos());
            return snapshot;
        }
    }

    private record HealthCache(Map<String, Object> result, long expiresAtNanos) {}

    /** 实际探测；只在缓存未命中时执行。 */
    private Map<String, Object> probeHealth() {
        var result = new LinkedHashMap<String, Object>();
        for (var topic : DataTopic.values()) {
            String t = topic.name();
            var enabled = adapters.stream()
                .anyMatch(a -> !disabled.contains(a.name()) && a.topics().contains(topic));
            var registered = adapters.stream()
                .anyMatch(a -> a.topics().contains(topic));

            if (!registered) {
                result.put(t, Map.of("registered", false));
                continue;
            }
            if (!enabled) {
                result.put(t, Map.of("registered", true, "available", false,
                    "error", "all adapters disabled after failures, awaiting recovery"));
                continue;
            }

            try {
                var items = fetch(topic, HEALTH_PROBE_CODE, Market.CN);
                if (!items.isEmpty()) {
                    result.put(t, Map.of("registered", true, "available", true));
                } else {
                    result.put(t, Map.of("registered", true, "available", false));
                }
            } catch (Exception e) {
                LOG.warn("Health probe failed for {}: {}", t, e.getMessage());
                result.put(t, Map.of("registered", true, "available", false, "error", e.getMessage()));
            }
        }
        return result;
    }

    /** 关闭健康探测调度器 — 热重启时防平台线程泄漏（此前无人关闭）。 */
    public void close() {
        recoveryScheduler.shutdownNow();
    }
}
