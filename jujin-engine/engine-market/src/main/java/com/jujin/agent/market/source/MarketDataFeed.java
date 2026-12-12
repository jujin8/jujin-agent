package com.jujin.agent.market.source;

import com.jujin.agent.market.client.TopicNormalizer;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;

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
public final class MarketDataFeed {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataFeed.class);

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
    /** 累计统计（成功/失败次数、最近时间、最近错误、最近耗时）；与熔断计数分开维护。 */
    private final ConcurrentHashMap<String, SourceStats> stats = new ConcurrentHashMap<>();
    private final ScheduledExecutorService recoveryScheduler;
    private final Object healthCacheLock = new Object();
    private volatile HealthCache healthCache;

    /** 单次 collect 的 deadline（实例字段：默认值不变，测试可注入更短的窗口）。 */
    private final Duration collectDeadline;

    @com.jujin.freeway.ioc.annotation.Inject
    public MarketDataFeed(List<SourceAdapter> adapters) {
        this(adapters, COLLECT_DEADLINE);
    }

    /** 可注入更短的 collect deadline（测试/嵌入场景）。 */
    public MarketDataFeed(List<SourceAdapter> adapters, Duration collectDeadline) {
        this.adapters = List.copyOf(adapters);
        this.collectDeadline = collectDeadline == null ? COLLECT_DEADLINE : collectDeadline;
        this.recoveryScheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("datafeed-recovery").factory());
        this.recoveryScheduler.scheduleAtFixedRate(
            this::recoverAdapters, 1, RECOVERY_INTERVAL.toMinutes(), TimeUnit.MINUTES);
    }

    // ═══════════════════════════════════════════════════════════════
    // Health-aware adapter routing
    // ═══════════════════════════════════════════════════════════════

    private record FailureRecord(int count, Instant lastFailure) {}

    /** 累计统计 — 与 {@link FailureRecord} 分开：成功会清零连续失败，但不会抹掉累计失败次数。 */
    private record SourceStats(int successCount, int failureCount,
                               Instant lastSuccess, Instant lastFailure,
                               String lastError, Long lastLatencyMs) {
        static final SourceStats EMPTY = new SourceStats(0, 0, null, null, null, null);
    }

    /** Called after each adapter failure. Disables adapter if threshold exceeded. */
    void recordFailure(SourceAdapter adapter, String error, long latencyMs) {
        String name = adapter.name();
        Instant now = Instant.now();
        FailureRecord rec = failures.merge(name,
            new FailureRecord(1, now),
            (old, __) -> new FailureRecord(old.count() + 1, now));
        stats.compute(name, (__, old) -> {
            var base = old == null ? SourceStats.EMPTY : old;
            return new SourceStats(base.successCount(), base.failureCount() + 1,
                base.lastSuccess(), now, error, latencyMs);
        });
        if (rec.count() >= FAILURE_THRESHOLD && !disabled.contains(name)) {
            disabled.add(name);
            LOG.warn("Adapter [{}] disabled after {} consecutive failures (last: {})",
                name, rec.count(), rec.lastFailure());
        }
    }

    /** Called after each successful adapter fetch. Resets failure count. */
    void recordSuccess(SourceAdapter adapter, long latencyMs) {
        String name = adapter.name();
        Instant now = Instant.now();
        FailureRecord prev = failures.remove(name);
        stats.compute(name, (__, old) -> {
            var base = old == null ? SourceStats.EMPTY : old;
            return new SourceStats(base.successCount() + 1, base.failureCount(),
                now, base.lastFailure(), base.lastError(), latencyMs);
        });
        if (prev != null) {
            LOG.info("Adapter [{}] recovered after {} failures", name, prev.count());
        }
    }

    /**
     * 只记录耗时，不动成功/失败计数 —— FIRST_HIT 里"正常返回但没命中数据"就是这种情况：
     * 它既不是成功命中，也没有异常，不能借此重置熔断计数（否则空结果会掩盖真实故障）。
     */
    void recordLatency(SourceAdapter adapter, long latencyMs) {
        stats.compute(adapter.name(), (__, old) -> {
            var base = old == null ? SourceStats.EMPTY : old;
            return new SourceStats(base.successCount(), base.failureCount(),
                base.lastSuccess(), base.lastFailure(), base.lastError(), latencyMs);
        });
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    /** 台账里展示异常原因：单行、短上限，避免把超长异常塞进工具输出。 */
    private static String briefCause(Throwable e) {
        String s = describe(e).replaceAll("\\s+", " ").strip();
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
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

    /**
     * 运行时数据源台账条目 —— 静态描述（{@link SourceDescriptor}）+ 健康度快照。
     *
     * <p>{@code registrationOrder} 从 0 开始、等于适配器注册顺序：数字越小越优先，
     * FIRST_HIT 先尝试它；MERGE 会并行取所有匹配源，最终可信度仍由 {@link DataItem#credibility()} 决定。
     */
    public record SourceInfo(
        String id,
        String provider,
        SourceDescriptor.Mode mode,
        SourceDescriptor.AsOfMode asOf,
        SourceDescriptor.CostTier costTier,
        Set<Market> writeBackMarkets,
        Set<DataTopic> topics,
        Set<Market> markets,
        int registrationOrder,
        /** 配置/凭证是否可用（{@link SourceAdapter#isEnabled()}），与失败熔断无关。 */
        boolean available,
        /** 连续失败触发的熔断是否打开。 */
        boolean circuitOpen,
        /** 实际会不会被路由尝试 = available && !circuitOpen。 */
        boolean routingEnabled,
        int consecutiveFailures,
        int successCount,
        int failureCount,
        Instant lastSuccess,
        Instant lastFailure,
        String lastError,
        Long lastLatencyMs,
        String authEnv,
        String notes) {

        /** 对外可展示的错误摘要（单行、≤160 字符、已脱敏）；原始值仍看 {@link #lastError()}。 */
        public String briefError() {
            return SourceErrorText.brief(lastError);
        }
    }

    /**
     * 只读台账 —— 按注册顺序返回每个数据源的静态描述与健康度。
     *
     * <p><b>绝不触发上游请求</b>：这里只读适配器的元数据（name/topics/markets/descriptor）
     * 和内存里的健康记录，不调用 {@link #healthCheck()}（那个会真实 fetch），
     * 也不调用任何适配器的 fetch。模型可以先放心查看，再决定要不要刷新。
     */
    public List<SourceInfo> sources() {
        var result = new ArrayList<SourceInfo>(adapters.size());
        for (int order = 0; order < adapters.size(); order++) {
            var a = adapters.get(order);
            String fallbackId = "adapter-" + order;
            String id = fallbackId;
            try {
                String declared = a.name();
                if (declared != null && !declared.isBlank()) id = declared;
            } catch (RuntimeException ignored) {
                // name() 自己坏了：用注册序号兜底，不能让整个台账失败
            }
            try {
                var d = a.descriptor();
                var st = stats.get(id);
                var rec = failures.get(id);
                boolean available = a.isEnabled();
                boolean circuitOpen = disabled.contains(id);
                result.add(new SourceInfo(
                    id,
                    d.provider(),
                    d.mode(),
                    d.asOf(),
                    d.costTier(),
                    Set.copyOf(d.writeBackMarkets()),
                    Set.copyOf(a.topics()),
                    Set.copyOf(a.markets()),
                    order,
                    available,
                    circuitOpen,
                    available && !circuitOpen,
                    rec == null ? 0 : rec.count(),
                    st == null ? 0 : st.successCount(),
                    st == null ? 0 : st.failureCount(),
                    st == null ? null : st.lastSuccess(),
                    st == null ? null : st.lastFailure(),
                    st == null ? null : st.lastError(),
                    st == null ? null : st.lastLatencyMs(),
                    d.authEnv(),
                    d.notes()));
            } catch (RuntimeException e) {
                // 单项元数据坏了只让这一项降级：其余源照常出现在台账里。
                String note = "台账读取失败: " + briefCause(e);
                result.add(new SourceInfo(
                    id, id, SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE,
                    SourceDescriptor.CostTier.FREE, Set.of(),
                    Set.of(), Set.of(), order, false, false, false,
                    0, 0, 0, null, null, null, null, null, note));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Get a snapshot of adapter health for diagnostics.
     *
     * <p>旧字段（enabled/topics/markets/failures/lastFailure）保持原样，
     * 供 {@code GET /api/datafeed} 的现有 DTO 映射使用；新字段是台账信息的超集。
     */
    public Map<String, Object> adapterHealth() {
        var result = new LinkedHashMap<String, Object>();
        for (var s : sources()) {
            var m = new LinkedHashMap<String, Object>();
            // 旧字段：enabled 仍表示"没被失败熔断"，保持 /api/datafeed 现有 DTO 语义不变。
            m.put("enabled", !s.circuitOpen());
            m.put("topics", s.topics().stream().map(Enum::name).toList());
            m.put("markets", s.markets().stream().map(Enum::name).toList());
            m.put("failures", s.consecutiveFailures());
            if (s.lastFailure() != null) m.put("lastFailure", s.lastFailure().toString());
            m.put("available", s.available());
            m.put("circuitOpen", s.circuitOpen());
            m.put("routingEnabled", s.routingEnabled());
            m.put("consecutiveFailures", s.consecutiveFailures());
            m.put("successCount", s.successCount());
            m.put("failureCount", s.failureCount());
            if (s.lastSuccess() != null) m.put("lastSuccess", s.lastSuccess().toString());
            if (s.lastError() != null) m.put("lastError", s.lastError());
            if (s.lastLatencyMs() != null) m.put("lastLatencyMs", s.lastLatencyMs());
            m.put("provider", s.provider());
            m.put("mode", s.mode().name());
            m.put("asOfMode", s.asOf().name());
            m.put("costTier", s.costTier().name());
            if (s.authEnv() != null) m.put("authEnv", s.authEnv());
            m.put("notes", s.notes());
            result.put(s.id(), m);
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
                var merged = collectAll(topic, code, market, asOfDate, Set.of(), Set.of());
                yield merged == null ? List.of() : List.of(merged);
            }
            case FIRST_HIT -> fetchFirstHit(topic, code, market, asOfDate, Set.of(), true);
        };
    }

    /** MERGE：从 ALL matching (enabled) adapters 并行收集，按可信度合并。 */
    public DataItem collect(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var merged = collectAll(topic, code, market, asOfDate, Set.of(), Set.of());
        return merged != null ? merged : TopicNormalizer.normalize(topic, List.of());
    }

    /**
     * 带路由策略的统一获取入口。
     *
     * <p>{@link SourceRouteProfile#QUALITY} = 现有 MERGE（并行全部可用源，按 credibility 合并）；
     * 其余策略 = 按 {@link #orderedCandidates} 排序后串行取首个非空结果。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                LocalDate asOfDate, SourceRouteProfile profile) {
        return fetch(topic, code, market, asOfDate, Set.of(), profile);
    }

    /**
     * 带路由策略 + 适配器排除集的统一获取入口。
     *
     * <p>{@code skipAdapters} 对 MERGE / FIRST_HIT 都生效：刷新类调用用它排除本地缓存源，
     * 避免"读旧数据"被当成"刷新成功"。普通采集/回填/诊断传空集即可。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                LocalDate asOfDate, Set<String> skipAdapters,
                                SourceRouteProfile profile) {
        return fetch(topic, code, market, asOfDate, skipAdapters, Set.of(), profile);
    }

    /**
     * 带路由策略 + 排除集 + 允许集（onlyAdapters）的统一获取入口。
     *
     * <p>过滤规则：{@code isEnabled && !circuitOpen && topic/market 匹配
     * && 不在 skipAdapters && (onlyAdapters 为空 || 在 onlyAdapters 中)}。
     * 两者同时存在时取交集；普通调用传空集即可。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                LocalDate asOfDate, Set<String> skipAdapters,
                                Set<String> onlyAdapters, SourceRouteProfile profile) {
        var p = SourceRouteProfile.orDefault(profile);
        var skip = skipAdapters == null ? Set.<String>of() : skipAdapters;
        var only = onlyAdapters == null ? Set.<String>of() : onlyAdapters;
        if (p.isMerge()) {
            var merged = collectAll(topic, code, market, asOfDate, skip, only);
            return merged == null ? List.of() : List.of(merged);
        }
        return fetchOrdered(topic, code, market, asOfDate, skip, only, true, p);
    }

    /**
     * 带路由策略的合并采集：QUALITY 走 MERGE；其余按策略取首个非空源，
     * 并用 {@link TopicNormalizer} 归一化成单条（与 collectAll 返回形状一致）。
     */
    public DataItem collect(DataTopic topic, String code, Market market,
                            LocalDate asOfDate, SourceRouteProfile profile) {
        return collect(topic, code, market, asOfDate, Set.of(), profile);
    }

    /**
     * 带路由策略 + 适配器排除集的合并采集。
     *
     * <p>刷新 quote 时传 {@code skipAdapters={db-kline}}：本地缓存不能冒充"刷新"，
     * profile 只在网络源之间排序；MERGE 也一样（网络全失败时返回空结果，不回落缓存）。
     */
    public DataItem collect(DataTopic topic, String code, Market market,
                            LocalDate asOfDate, Set<String> skipAdapters,
                            SourceRouteProfile profile) {
        return collect(topic, code, market, asOfDate, skipAdapters, Set.of(), profile);
    }

    /**
     * 带路由策略 + 排除集 + 允许集的合并采集（允许集非空时只走这些源，失败不回落）。
     */
    public DataItem collect(DataTopic topic, String code, Market market,
                            LocalDate asOfDate, Set<String> skipAdapters,
                            Set<String> onlyAdapters, SourceRouteProfile profile) {
        var p = SourceRouteProfile.orDefault(profile);
        var skip = skipAdapters == null ? Set.<String>of() : skipAdapters;
        var only = onlyAdapters == null ? Set.<String>of() : onlyAdapters;
        if (p.isMerge()) {
            var merged = collectAll(topic, code, market, asOfDate, skip, only);
            return merged != null ? merged : TopicNormalizer.normalize(topic, List.of());
        }
        var items = fetchOrdered(topic, code, market, asOfDate, skip, only, true, p);
        return TopicNormalizer.normalize(topic, items);
    }

    /**
     * 一次并行采集中的待完成调用（adapter + future + **结算权** + 起始时间）。
     *
     * <p>{@code settled} 是原子结算权：任务侧与 deadline 侧谁先 CAS 成功，谁负责写台账统计，
     * 避免"任务成功记了一次成功、等待侧又记一次超时失败"（或反过来把连续失败清零）。
     */
    private record Pending(SourceAdapter adapter,
                           java.util.concurrent.Future<List<DataItem>> future,
                           java.util.concurrent.atomic.AtomicBoolean settled,
                           long startedNanos) {}

    private DataItem collectAll(DataTopic topic, String code, Market market,
                                LocalDate asOfDate, Set<String> skipAdapters,
                                Set<String> onlyAdapters) {
        var candidates = adapters.stream()
            .filter(a -> a.isEnabled() && !disabled.contains(a.name())
                && !skipAdapters.contains(a.name())
                && (onlyAdapters.isEmpty() || onlyAdapters.contains(a.name()))
                && a.topics().contains(topic) && a.markets().contains(market))
            .toList();
        if (candidates.isEmpty()) return null;

        var allItems = new ArrayList<DataItem>();
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var pending = new ArrayList<Pending>();
            for (var a : candidates) {
                long started = System.nanoTime();
                var settled = new java.util.concurrent.atomic.AtomicBoolean(false);
                var future = exec.submit(() -> {
                    try {
                        var items = a.fetch(topic, code, market, asOfDate);
                        long latencyMs = elapsedMs(started);
                        // 原子结算：只有抢到结算权的一侧写统计（超时侧也可能抢到）。
                        if (!settled.compareAndSet(false, true)) return List.<DataItem>of();
                        if (items == null || items.isEmpty()) {
                            // 空结果只记耗时：上游吞异常返回空时，不能把它当成功把熔断"治好"。
                            recordLatency(a, latencyMs);
                            return List.<DataItem>of();
                        }
                        recordSuccess(a, latencyMs);
                        return items;
                    } catch (Exception e) {
                        if (settled.compareAndSet(false, true)) {
                            recordFailure(a, describe(e), elapsedMs(started));
                        }
                        LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
                        return List.<DataItem>of();
                    }
                });
                pending.add(new Pending(a, future, settled, started));
            }
            // 并行等待 + 统一 deadline：已完成的直接收，未完成且超时的取消（虚拟线程不空转）
            long deadline = System.nanoTime() + collectDeadline.toNanos();
            for (var p : pending) {
                long remain = deadline - System.nanoTime();
                if (remain <= 0) {
                    if (p.future().isDone()) {
                        // 已完成但还没被收走：收下结果，别让"前面慢源拖到 deadline"把已完成的数据丢掉。
                        collectDone(p, allItems);
                    } else if (p.settled().compareAndSet(false, true)) {
                        p.future().cancel(true);
                        recordFailure(p.adapter(), timeoutMessage(), elapsedMs(p.startedNanos()));
                        LOG.warn("{} timed out for {}@{} after {}s", p.adapter().name(), code, market,
                            collectDeadline.toSeconds());
                    } else {
                        // 任务已自行结算（统计已写），等它返回结果即可。
                        p.future().cancel(false);
                        collectDone(p, allItems);
                    }
                    continue;
                }
                try {
                    var items = p.future().get(remain, TimeUnit.NANOSECONDS);
                    if (items != null) allItems.addAll(items);
                } catch (TimeoutException e) {
                    if (p.settled().compareAndSet(false, true)) {
                        p.future().cancel(true);
                        recordFailure(p.adapter(), timeoutMessage(), elapsedMs(p.startedNanos()));
                        LOG.warn("{} timed out for {}@{} after {}s", p.adapter().name(), code, market,
                            collectDeadline.toSeconds());
                    } else {
                        // 结算权已被任务拿走：不要取消它的正常返回，尽量收下结果。
                        p.future().cancel(false);
                        collectDone(p, allItems);
                    }
                } catch (java.util.concurrent.ExecutionException e) {
                    // 适配器内部异常已在任务内捕获记录
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    for (var pp : pending) {
                        if (pp.settled().compareAndSet(false, true)) {
                            pp.future().cancel(true);
                        } else {
                            pp.future().cancel(false);
                        }
                    }
                    break;
                }
            }
        } finally {
            // ExecutorService.close() performs an orderly shutdown and waits for every task.
            // A provider that ignores interruption can therefore defeat collectDeadline.
            // shutdownNow() requests cancellation without making the caller wait for that provider.
            exec.shutdownNow();
        }
        return TopicNormalizer.normalize(topic, allItems);
    }

    /** 收下一个已完成/已结算任务的结果（短等待，避免异常卡住等待线程）。 */
    private void collectDone(Pending p, List<DataItem> allItems) {
        try {
            var items = p.future().get(1, TimeUnit.SECONDS);
            if (items != null) allItems.addAll(items);
        } catch (TimeoutException e) {
            p.future().cancel(true);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException ignored) {
            // 失败已在任务内记账；已取消的任务没有结果可收
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String timeoutMessage() {
        return "timeout after " + collectDeadline.toSeconds() + "s";
    }

    /**
     * FIRST_HIT：按注册优先级串行尝试，返回首个非空结果（failover chain）。
     * 自动跳过健康追踪禁用的适配器。等价于 {@code fetch(topic, code, market, null, Mode.FIRST_HIT)}。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        return fetchFirstHit(topic, code, market, null, Set.of(), true);
    }

    /**
     * FIRST_HIT + 适配器排除集 — 回填等需要"强制走网络源"的场景使用。
     * 例如 K 线回填必须排除本地缓存适配器 {@code db-kline}，否则只要本地有窗口内
     * 数据链就停在缓存，网络刷新永远不执行（历史缺陷：回填永不刷新陈旧数据）。
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market, Set<String> skipAdapters) {
        return fetchFirstHit(topic, code, market, null, skipAdapters != null ? skipAdapters : Set.of(), true);
    }

    /** 一个参与路由的候选源 —— 排序键提前算好，排序期不再调用 adapter，避免元数据异常影响比较。 */
    private record Candidate(SourceAdapter adapter, int order, long latencyMs,
                             int costRank, int modeRank) {}

    /**
     * 统一候选过滤 + 排序。
     *
     * <p>过滤条件对四种 profile 一致：{@code isEnabled && !circuitOpen && topic/market 匹配
     * && 不在 skipAdapters && (onlyAdapters 为空 || 在 onlyAdapters 中)}。排序：
     * <ul>
     *   <li>QUALITY：注册顺序（MERGE 实际不用此顺序，保留语义）</li>
     *   <li>SPEED：最近一次实测 lastLatencyMs 升序，未知延迟排后，再按注册顺序</li>
     *   <li>COST：costTier(FREE&lt;FREE_TIER&lt;PAID)，再按本地缓存/派生/实时，再注册顺序</li>
     *   <li>LOCAL_FIRST：本地缓存/派生/实时，再 costTier，再注册顺序</li>
     * </ul>
     *
     * <p>元数据容错：{@code descriptor()} 抛异常按 LIVE/FREE 默认排序；{@code name()/topics()/
     * markets()/isEnabled()} 抛异常的源直接跳过（日志留痕），绝不让路由崩溃。
     */
    private List<SourceAdapter> orderedCandidates(DataTopic topic, Market market,
                                                  Set<String> skipAdapters,
                                                  Set<String> onlyAdapters,
                                                  SourceRouteProfile profile) {
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < adapters.size(); i++) {
            var a = adapters.get(i);
            try {
                if (!a.isEnabled() || disabled.contains(a.name()) || skipAdapters.contains(a.name())
                    || (!onlyAdapters.isEmpty() && !onlyAdapters.contains(a.name()))
                    || !a.topics().contains(topic) || !a.markets().contains(market)) {
                    continue;
                }
                var d = descriptorOrFallback(a);
                candidates.add(new Candidate(a, i, latencyOf(a), costRank(d), modeRank(d)));
            } catch (RuntimeException e) {
                LOG.warn("Skip adapter during routing (metadata error): {}", e.getMessage());
            }
        }
        var byOrder = Comparator.comparingInt(Candidate::order);
        switch (SourceRouteProfile.orDefault(profile)) {
            case SPEED -> candidates.sort(
                Comparator.comparingLong(Candidate::latencyMs).thenComparing(byOrder));
            case COST -> candidates.sort(
                Comparator.comparingInt(Candidate::costRank)
                    .thenComparingInt(Candidate::modeRank).thenComparing(byOrder));
            case LOCAL_FIRST -> candidates.sort(
                Comparator.comparingInt(Candidate::modeRank)
                    .thenComparingInt(Candidate::costRank).thenComparing(byOrder));
            case QUALITY -> { /* 注册顺序 */ }
        }
        return candidates.stream().map(Candidate::adapter).toList();
    }

    /** descriptor 异常时的兜底：按 LIVE/FREE 默认排序，不中断路由。 */
    private SourceDescriptor descriptorOrFallback(SourceAdapter a) {
        try {
            var d = a.descriptor();
            return d != null ? d : SourceDescriptor.live(a.name());
        } catch (RuntimeException e) {
            LOG.debug("descriptor() failed for {}: {}", a.name(), e.getMessage());
            return SourceDescriptor.live(a.name());
        }
    }

    private long latencyOf(SourceAdapter a) {
        var st = stats.get(a.name());
        return st == null || st.lastLatencyMs() == null ? Long.MAX_VALUE : st.lastLatencyMs();
    }

    private static int costRank(SourceDescriptor d) {
        return switch (d.costTier()) {
            case FREE -> 0;
            case FREE_TIER -> 1;
            case PAID -> 2;
        };
    }

    private static int modeRank(SourceDescriptor d) {
        return switch (d.mode()) {
            case LOCAL_CACHE -> 0;
            case DERIVED -> 1;
            case LIVE -> 2;
        };
    }

    /** 按 profile 排序后串行尝试，返回首个非空结果；全部空/失败返回空列表。 */
    private List<DataItem> fetchOrdered(DataTopic topic, String code, Market market,
                                        LocalDate asOfDate, Set<String> skipAdapters,
                                        Set<String> onlyAdapters, boolean recordHealth,
                                        SourceRouteProfile profile) {
        List<String> errors = new ArrayList<>();
        for (var a : orderedCandidates(topic, market, skipAdapters, onlyAdapters, profile)) {
            long started = System.nanoTime();
            try {
                var items = a.fetch(topic, code, market, asOfDate);
                long latencyMs = elapsedMs(started);
                if (!items.isEmpty()) {
                    if (recordHealth) recordSuccess(a, latencyMs);
                    LOG.debug("{} → {} items for {}@{}", a.name(), items.size(), code, market);
                    return items;
                }
                // 正常返回但没命中：记录耗时，不记成功也不记失败（不能借空结果重置熔断）。
                if (recordHealth) recordLatency(a, latencyMs);
            } catch (Exception e) {
                if (recordHealth) recordFailure(a, describe(e), elapsedMs(started));
                errors.add(a.name() + ": " + e.getMessage());
                LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            LOG.warn("All adapters failed for {}@{}: {}", code, market, errors);
        }
        return List.of();
    }

    /**
     * @param recordHealth 是否把本次调用写入业务台账统计。健康探测传 {@code false}：
     *                     探测只是看一眼，不能改写 successCount/lastSuccess/lastLatency，
     *                     也不能让熔断源因为被探测到而看起来"恢复"了。
     */
    private List<DataItem> fetchFirstHit(DataTopic topic, String code, Market market,
                                         LocalDate asOfDate, Set<String> skipAdapters,
                                         boolean recordHealth) {
        return fetchOrdered(topic, code, market, asOfDate, skipAdapters, Set.of(),
            recordHealth, SourceRouteProfile.QUALITY);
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
                .anyMatch(a -> a.isEnabled() && !disabled.contains(a.name()) && a.topics().contains(topic));
            var registered = adapters.stream()
                .anyMatch(a -> a.topics().contains(topic));

            if (!registered) {
                result.put(t, Map.of("registered", false));
                continue;
            }
            if (!enabled) {
                boolean anyAvailable = adapters.stream()
                    .anyMatch(a -> a.isEnabled() && a.topics().contains(topic));
                result.put(t, Map.of("registered", true, "available", false,
                    "error", anyAvailable
                        ? "all adapters disabled after failures, awaiting recovery"
                        : "no available adapter (credentials/config missing)"));
                continue;
            }

            try {
                // 探测每个已注册市场，而不是只用 CN 的 600519。否则 US/HK-only
                // topics 被错误标记为 unavailable，即使其适配器完全健康。
                boolean available = false;
                var markets = adapters.stream()
                    .filter(a -> a.isEnabled() && !disabled.contains(a.name()) && a.topics().contains(topic))
                    .flatMap(a -> a.markets().stream())
                    .distinct()
                    .toList();
                for (var market : markets) {
                    String code = healthProbeCode(market);
                    var items = fetchFirstHit(topic, code, market, null, Set.of(), false);
                    if (!items.isEmpty()) {
                        available = true;
                        break;
                    }
                }
                result.put(t, Map.of("registered", true, "available", available));
            } catch (Exception e) {
                LOG.warn("Health probe failed for {}: {}", t, e.getMessage());
                result.put(t, Map.of("registered", true, "available", false, "error", e.getMessage()));
            }
        }
        return result;
    }


    /** 代表性只读探针代码；每个市场都必须用该市场自己的代码/适配器路径。 */
    private static String healthProbeCode(Market market) {
        return switch (market) {
            case CN -> HEALTH_PROBE_CODE;
            case US -> "AAPL";
            case HK -> "00700";
        };
    }

    /** 关闭健康探测调度器 — 热重启时防平台线程泄漏（此前无人关闭）。 */
    public void close() {
        recoveryScheduler.shutdownNow();
    }
}

