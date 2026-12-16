package com.jujin.agent.market.store;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-diagnosis data isolation envelope.
 *
 * <p>Created by {@link TopicDataResolver#newSession} at the start of each diagnosis.
 * Tracks which topics have been resolved and caches results for the lifetime
 * of the diagnosis. When 6 analysts all request NEWS, only the first triggers
 * a cache-or-fetch; the rest get the session-cached result.
 *
 * <p><b>Thread Safety</b>: This class is thread-safe for concurrent reads and writes.
 * The {@code resolved} and {@code resolvedAt} maps use {@link ConcurrentHashMap} to
 * allow parallel {@code query()} calls from multiple analyst nodes during the DAG
 * fork-join execution phase. Example: 7 analysts run in parallel on virtual threads,
 * each calling {@code TopicDataResolver.query(session, spec)} concurrently — the first
 * to request a topic triggers fetch, subsequent calls get the cached result.
 *
 * <p><b>Lifecycle</b>: Created at diagnosis start, discarded after diagnosis completes.
 * No cross-diagnosis sharing — each diagnosis gets its own session instance.
 *
 * <p><b>Isolation</b>: Backtest mode uses {@code asOfDate} to filter cached data,
 * ensuring point-in-time replay without leaking future data.
 *
 * <p>{@link #extend()} creates a child session that inherits already-resolved
 * topics but can re-fetch with stricter freshness requirements — used by
 * multi-round LLM data deepening (currently unused, reserved for future).
 */
public final class DataSession {

    private final String code;
    private final Market market;
    private final LocalDate asOfDate;
    private final Map<DataTopic, List<DataItem>> resolved = new ConcurrentHashMap<>();
    private final Map<DataTopic, Instant> resolvedAt = new ConcurrentHashMap<>();
    private final Map<DataTopic, java.util.concurrent.CompletableFuture<List<DataItem>>> inFlight =
        new ConcurrentHashMap<>();

    public DataSession(String code, Market market, LocalDate asOfDate) {
        this.code = code;
        this.market = market;
        this.asOfDate = asOfDate;
    }

    /** Create a child session for multi-round deepening — inherits resolved topics. */
    public DataSession extend() {
        var child = new DataSession(code, market, asOfDate);
        child.resolved.putAll(this.resolved);
        child.resolvedAt.putAll(this.resolvedAt);
        return child;
    }

    // ── package-private: only TopicDataResolver mutates ──────────

    List<DataItem> getResolved(DataTopic topic) {
        return resolved.get(topic);
    }

    Instant getResolvedAt(DataTopic topic) {
        return resolvedAt.get(topic);
    }

    synchronized void recordResolved(DataTopic topic, List<DataItem> items) {
        resolved.put(topic, items);
        resolvedAt.put(topic, Instant.now());
    }

    /** 单飞占位：返回已有在途 future；null 表示当前调用者是该 topic 的唯一加载者。 */
    java.util.concurrent.CompletableFuture<List<DataItem>> putFlightIfAbsent(
            DataTopic topic, java.util.concurrent.CompletableFuture<List<DataItem>> mine) {
        return inFlight.putIfAbsent(topic, mine);
    }

    void clearFlight(DataTopic topic,
                     java.util.concurrent.CompletableFuture<List<DataItem>> mine) {
        inFlight.remove(topic, mine);
    }

    // ── public accessors ──────────────────────────────────────

    public String code() { return code; }
    public Market market() { return market; }
    public LocalDate asOfDate() { return asOfDate; }

    public int resolvedCount() { return resolved.size(); }

    public String summary() {
        return code + "|" + market + "|" + (asOfDate != null ? asOfDate : "live")
            + " — " + resolvedCount() + " topics resolved";
    }
}
