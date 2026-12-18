package com.jujin.agent.app;

import com.jujin.agent.llm.LlmUsageTracker;
import com.jujin.agent.market.client.HttpExecutor;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Centralized metrics collector — subscribes to MetricEvent via EventBus
 * and aggregates statistics for the {@code /api/metrics} endpoint.
 *
 * <p>Thread-safe: all counters use atomic operations or concurrent data structures.
 *
 * <p>Lifecycle: initialized at startup via RuntimeHook, subscribes to EventBus.
 */
public final class MetricsCollector {

    private static final Logger LOG = LoggerFactory.getLogger(MetricsCollector.class);

    // ── Cache metrics ──────────────────────────────────────────
    private final Map<String, LongAdder> cacheHits = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> cacheMisses = new ConcurrentHashMap<>();

    // ── Adapter metrics ────────────────────────────────────────
    private final Map<String, LatencyStats> adapterLatency = new ConcurrentHashMap<>();

    // ── Diagnosis metrics ──────────────────────────────────────
    private final LongAdder diagnosisTotal = new LongAdder();
    private final LongAdder diagnosisSuccess = new LongAdder();
    private final LongAdder diagnosisFailure = new LongAdder();
    private final AtomicLong lastDiagnosisDurationMs = new AtomicLong();

    // ── Data collection ────────────────────────────────────────
    private final AtomicLong lastCollectionStockCount = new AtomicLong();
    private final AtomicLong lastCollectionDurationMs = new AtomicLong();
    private volatile Instant lastCollectionTime = null;

    // ── Startup time ───────────────────────────────────────────
    private final Instant startTime = Instant.now();

    @Inject
    public MetricsCollector(EventBus bus) {
        LOG.info("MetricsCollector initializing, subscribing to MetricEvent");

        // Subscribe to all metric events
        bus.subscribeEvent(MetricEvent.CacheHit.class, this::onCacheHit);
        bus.subscribeEvent(MetricEvent.CacheMiss.class, this::onCacheMiss);
        bus.subscribeEvent(MetricEvent.AdapterLatency.class, this::onAdapterLatency);
        bus.subscribeEvent(MetricEvent.DiagnosisStarted.class, this::onDiagnosisStarted);
        bus.subscribeEvent(MetricEvent.DiagnosisSuccess.class, this::onDiagnosisSuccess);
        bus.subscribeEvent(MetricEvent.DiagnosisFailure.class, this::onDiagnosisFailure);
        bus.subscribeEvent(MetricEvent.DataCollectionComplete.class, this::onDataCollection);

        LOG.info("MetricsCollector ready");
    }

    // ── Event handlers ─────────────────────────────────────────

    private void onCacheHit(MetricEvent.CacheHit event) {
        cacheHits.computeIfAbsent(event.cacheType(), k -> new LongAdder()).increment();
    }

    private void onCacheMiss(MetricEvent.CacheMiss event) {
        cacheMisses.computeIfAbsent(event.cacheType(), k -> new LongAdder()).increment();
    }

    private void onAdapterLatency(MetricEvent.AdapterLatency event) {
        adapterLatency.computeIfAbsent(event.adapterName(), k -> new LatencyStats())
            .record(event.milliseconds());
    }

    private void onDiagnosisStarted(MetricEvent.DiagnosisStarted event) {
        diagnosisTotal.increment();
    }

    private void onDiagnosisSuccess(MetricEvent.DiagnosisSuccess event) {
        diagnosisSuccess.increment();
        lastDiagnosisDurationMs.set(event.durationMs());
    }

    private void onDiagnosisFailure(MetricEvent.DiagnosisFailure event) {
        diagnosisFailure.increment();
        LOG.warn("Diagnosis failed for {}: {}", event.code(), event.error());
    }

    private void onDataCollection(MetricEvent.DataCollectionComplete event) {
        lastCollectionStockCount.set(event.stockCount());
        lastCollectionDurationMs.set(event.durationMs());
        lastCollectionTime = Instant.now();
    }

    // ── Public API ─────────────────────────────────────────────

    /**
     * Generate the metrics report —— **DTO 唯一构造点**（handler 不再拼 Map）。
     */
    public com.jujin.agent.http.dto.MetricsViews.SystemReport report() {
        long totalHits = cacheHits.values().stream().mapToLong(LongAdder::sum).sum();
        long totalMisses = cacheMisses.values().stream().mapToLong(LongAdder::sum).sum();
        long total = totalHits + totalMisses;
        var cache = new com.jujin.agent.http.dto.MetricsViews.CacheSection(
            total > 0 ? (double) totalHits / total : 0.0, totalHits, totalMisses,
            cacheStatsByType());

        // 真实数据来自 HttpExecutor 的每 host 观测；AdapterLatency 事件保留作扩展入口。
        var adapters = new java.util.LinkedHashMap<String, com.jujin.agent.http.dto.MetricsViews.Latency>();
        for (var entry : HttpExecutor.latencyStats().entrySet()) {
            var l = entry.getValue();
            adapters.put(l.host(), new com.jujin.agent.http.dto.MetricsViews.Latency(
                l.requests(), l.avgMillis(), l.minMillis(), l.maxMillis()));
        }
        for (var entry : adapterLatency.entrySet()) {
            adapters.put(entry.getKey(), entry.getValue().toView());
        }

        long diagTotal = diagnosisTotal.sum();
        long diagSuccess = diagnosisSuccess.sum();
        long diagFail = diagnosisFailure.sum();
        var diagnosis = new com.jujin.agent.http.dto.MetricsViews.DiagnosisSection(
            diagTotal, diagSuccess, diagFail,
            diagTotal > 0 ? (double) diagSuccess / diagTotal : 0.0,
            lastDiagnosisDurationMs.get());

        var usage = LlmUsageTracker.snapshot();
        // 进程级用量没有内置计价表：成本未知用 "-" 表示，不再伪造 "$0.00"。
        var llm = new com.jujin.agent.http.dto.MetricsViews.CostSection(
            usage.promptTokens() + usage.completionTokens(), "-");

        com.jujin.agent.http.dto.MetricsViews.CollectionSection collection = null;
        if (lastCollectionTime != null) {
            collection = new com.jujin.agent.http.dto.MetricsViews.CollectionSection(
                lastCollectionTime.toString(), lastCollectionStockCount.get(),
                lastCollectionDurationMs.get());
        }

        return new com.jujin.agent.http.dto.MetricsViews.SystemReport(
            formatDuration(Duration.between(startTime, Instant.now())),
            startTime.toString(), cache, adapters, diagnosis, llm, collection);
    }

    private Map<String, com.jujin.agent.http.dto.MetricsViews.CacheStats> cacheStatsByType() {
        var result = new java.util.LinkedHashMap<String, com.jujin.agent.http.dto.MetricsViews.CacheStats>();
        var allTypes = new java.util.TreeSet<String>();
        allTypes.addAll(cacheHits.keySet());
        allTypes.addAll(cacheMisses.keySet());

        for (String type : allTypes) {
            long hits = cacheHits.getOrDefault(type, new LongAdder()).sum();
            long misses = cacheMisses.getOrDefault(type, new LongAdder()).sum();
            long total = hits + misses;
            result.put(type, new com.jujin.agent.http.dto.MetricsViews.CacheStats(
                hits, misses, total > 0 ? (double) hits / total : 0.0));
        }
        return result;
    }

    private static String formatDuration(Duration d) {
        long hours = d.toHours();
        long mins = d.toMinutesPart();
        long secs = d.toSecondsPart();
        return String.format("%dh %dm %ds", hours, mins, secs);
    }

    // ── Latency statistics helper ──────────────────────────────

    private static class LatencyStats {
        private final LongAdder count = new LongAdder();
        private final LongAdder sum = new LongAdder();
        private volatile long min = Long.MAX_VALUE;
        private volatile long max = Long.MIN_VALUE;

        synchronized void record(long ms) {
            count.increment();
            sum.add(ms);
            if (ms < min) min = ms;
            if (ms > max) max = ms;
        }

        com.jujin.agent.http.dto.MetricsViews.Latency toView() {
            long cnt = count.sum();
            return new com.jujin.agent.http.dto.MetricsViews.Latency(
                cnt, cnt > 0 ? sum.sum() / cnt : 0,
                min == Long.MAX_VALUE ? 0 : min,
                max == Long.MIN_VALUE ? 0 : max);
        }
    }
}
