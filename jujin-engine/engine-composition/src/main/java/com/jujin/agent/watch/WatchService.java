package com.jujin.agent.watch;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.storage.AccountContext;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 事件盯盘的**合并、去重、限流、复核编排**。
 *
 * <h2>四条纪律</h2>
 * <ol>
 *   <li><b>按 delivery id 去重</b>：{@link WatchEvent#eventId()} 是幂等键，重复扫描不重复入库；</li>
 *   <li><b>15 秒合并</b>：一次扫描内的多条事件合成一批，避免一条公告触发多轮；</li>
 *   <li><b>同一账户单飞 + 两轮至少间隔 5 分钟</b>：复核在跑时新事件只入 pending；</li>
 *   <li><b>每日上限</b>：达到上限后显式记一条“跳过”，不静默把事件吞掉。</li>
 * </ol>
 *
 * <p>事件与复核都落在会话 {@value #SESSION_ID}（账户分区）的事件流里：
 * 不需要第二份数据库。pending 队列在内存里加速，
 * 但首次加载/启动恢复时从 {@code watch_event} + {@code watch_review.eventIds}
 * 重建未复核事件，因此进程重启不会丢待复核批次。
 */
public final class WatchService implements AutoCloseable {

    public static final String SESSION_ID = "watch";

    private static final Logger LOG = LoggerFactory.getLogger(WatchService.class);

    /** 一次复核最多带多少条事件，避免一个批次把 prompt 撑爆。 */
    static final int MAX_BATCH = 8;

    private final SessionStorePort sessions;
    private final SessionHub hub;
    private final AccountDirectoryPort accounts;
    private final WatchReviewer reviewer;
    private final EventBus bus;
    private final Clock clock;
    private final long mergeWindowMs;
    private final long minIntervalMs;
    private final int maxReviewsPerDay;

    private final Map<String, AccountState> states = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "watch-merge");
            t.setDaemon(true);
            return t;
        });

    @Inject
    public WatchService(SessionStorePort sessions, SessionHub hub,
                        AccountDirectoryPort accounts, WatchReviewer reviewer,
                        EventBus bus, Clock clock,
                        @Symbol("${agent.watch.merge-window-ms:15000}") long mergeWindowMs,
                        @Symbol("${agent.watch.min-interval-ms:300000}") long minIntervalMs,
                        @Symbol("${agent.watch.max-reviews-per-day:20}") int maxReviewsPerDay) {
        this.sessions = sessions;
        this.hub = hub;
        this.accounts = accounts;
        this.reviewer = reviewer;
        this.bus = bus;
        this.clock = clock == null ? Clock.system(MarketTime.CN_ZONE) : clock;
        this.mergeWindowMs = Math.max(1, mergeWindowMs);
        this.minIntervalMs = Math.max(0, minIntervalMs);
        this.maxReviewsPerDay = Math.max(1, maxReviewsPerDay);
    }

    /** 测试/无真实复核器装配。 */
    public WatchService(SessionStorePort sessions, AccountDirectoryPort accounts,
                        WatchReviewer reviewer, Clock clock,
                        long mergeWindowMs, long minIntervalMs, int maxReviewsPerDay) {
        this(sessions, null, accounts, reviewer, null, clock,
            mergeWindowMs, minIntervalMs, maxReviewsPerDay);
    }

    /**
     * 接收一条事件。返回 true = 首次入库并排入复核；false = 重复/账户不存在。
     *
     * <p>事件先落事件流再进 pending：即使进程在合并窗口内退出，审计记录仍在。
     */
    public boolean ingest(WatchEvent event) {
        if (event == null || accounts.find(event.accountId()).isEmpty()) return false;
        var st = state(event.accountId());
        synchronized (st.lock) {
            load(st, event.accountId());
            if (!st.seen.add(event.eventId())) return false;
            recorder(event.accountId()).progress(SessionEventType.WATCH_EVENT.type(), event.toMap());
            st.pending.add(event);
            scheduleLocked(st, event.accountId(), mergeWindowMs);
        }
        return true;
    }

    /** 供测试/运维手动触发；正常由合并定时器调用。 */
    public void flush(String accountId) {
        if (accountId == null) return;
        var st = state(accountId);
        List<WatchEvent> batch;
        synchronized (st.lock) {
            load(st, accountId);
            st.scheduled = null;
            if (st.running || st.pending.isEmpty()) return;
            long now = clock.millis();
            long wait = st.lastReviewAt + minIntervalMs - now;
            if (wait > 0) {
                scheduleLocked(st, accountId, wait);
                return;
            }
            rollover(st, now);
            if (st.reviewsToday >= maxReviewsPerDay) {
                var dropped = new ArrayList<WatchEvent>(st.pending);
                st.pending.clear();
                recordReview(accountId, dropped, WatchReviewer.ReviewResult.failed(
                    "今日复核次数已达上限（" + maxReviewsPerDay + "），事件未自动复核"), now, now);
                LOG.warn("[watch] account={} 今日复核达到上限，跳过 {} 条事件",
                    accountId, dropped.size());
                return;
            }
            batch = new ArrayList<>();
            while (!st.pending.isEmpty() && batch.size() < MAX_BATCH) {
                batch.add(st.pending.pollFirst());
            }
            st.running = true;
            st.lastReviewAt = now;
            st.reviewsToday++;
        }

        Thread.ofVirtual().name("watch-review-" + accountId).start(() -> runReview(accountId, batch));
    }

    private void runReview(String accountId, List<WatchEvent> batch) {
        long startedAt = clock.millis();
        var st = state(accountId);
        try {
            WatchReviewer.ReviewResult result;
            try {
                var account = accounts.find(accountId).orElse(null);
                result = account == null
                    ? WatchReviewer.ReviewResult.failed("账户不存在")
                    : reviewer.review(account, List.copyOf(batch));
            } catch (RuntimeException e) {
                LOG.warn("[watch] 复核失败 account={}: {}", accountId, e.getMessage());
                result = WatchReviewer.ReviewResult.failed(
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            long finishedAt = clock.millis();
            synchronized (st.lock) {
                try {
                    recordReview(accountId, batch, result, startedAt, finishedAt);
                } catch (RuntimeException e) {
                    LOG.warn("[watch] 记录复核结果失败 account={}: {}", accountId, e.getMessage());
                }
            }
        } finally {
            synchronized (st.lock) {
                st.running = false;
                if (!st.pending.isEmpty()) {
                    long wait = Math.max(1, st.lastReviewAt + minIntervalMs - clock.millis());
                    scheduleLocked(st, accountId, wait);
                }
            }
        }
    }

    private void recordReview(String accountId, List<WatchEvent> batch,
                              WatchReviewer.ReviewResult result, long startedAt, long finishedAt) {
        var data = new LinkedHashMap<String, Object>();
        data.put("eventIds", batch.stream().map(WatchEvent::eventId).toList());
        data.put("ok", result.ok());
        data.put("text", result.text());
        data.put("error", result.error());
        if (!result.turnId().isBlank()) data.put("turnId", result.turnId());
        data.put("startedAt", startedAt);
        data.put("finishedAt", finishedAt);
        data.put("reviewedAt", Instant.ofEpochMilli(finishedAt).toString());
        recorder(accountId).progress(SessionEventType.WATCH_REVIEW.type(), data);
        if (bus != null) {
            String summary = result.ok() ? result.text() : result.error();
            bus.publishEvent(new NotifyEvent.WatchReview(accountId, SESSION_ID,
                batch.isEmpty() ? "" : batch.get(0).eventId(), truncate(summary, 500),
                result.turnId(), result.ok()));
        }
    }

    private void scheduleLocked(AccountState st, String accountId, long delayMs) {
        if (st.scheduled != null && !st.scheduled.isDone()) return;
        st.scheduled = scheduler.schedule(() -> flush(accountId),
            Math.max(1, delayMs), TimeUnit.MILLISECONDS);
    }

    private void rollover(AccountState st, long now) {
        LocalDate day = Instant.ofEpochMilli(now).atZone(clock.getZone()).toLocalDate();
        if (!day.equals(st.reviewDay)) {
            st.reviewDay = day;
            st.reviewsToday = 0;
        }
    }

    private AccountState state(String accountId) {
        return states.computeIfAbsent(accountId, ignored -> new AccountState());
    }

    /**
     * 从事件流恢复去重集合、pending、上次复核时间与今日次数；每个进程生命周期只做一次。
     *
     * <p>pending = 事件流里出现、但没有被任何 {@code watch_review.eventIds} 覆盖的事件
     * （保持事件流顺序）。已复核、因每日上限跳过（同样写了 review）的事件都不会重新入队；
     * 复核进行中崩溃、尚未写 review 的事件会被恢复 —— at-least-once。
     */
    private void load(AccountState st, String accountId) {
        // 会话被永久删除后，内存里的 seen/计数不能继续冒充存储状态。
        if (!sessions.exists(accountId, SESSION_ID)) {
            st.seen.clear();
            st.pending.clear();
            st.lastReviewAt = 0;
            st.reviewsToday = 0;
            st.reviewDay = null;
            st.loaded = true;
            return;
        }
        if (st.loaded) return;
        st.loaded = true;
        var events = new ArrayList<WatchEvent>();
        var reviewed = new HashSet<String>();
        for (var e : sessions.events(accountId, SESSION_ID)) {
            var d = e.data();
            if (d == null) continue;
            if (SessionEventType.WATCH_EVENT.type().equals(e.type())) {
                var event = WatchEvent.fromMap(d);
                if (event == null) {
                    LOG.warn("[watch] account={} 跳过损坏的 watch_event: {}",
                        accountId, string(d.get("eventId")));
                    continue;
                }
                if (st.seen.add(event.eventId())) events.add(event);
                continue;
            }
            if (!SessionEventType.WATCH_REVIEW.type().equals(e.type())) continue;
            Object ids = d.get("eventIds");
            if (ids instanceof List<?> list) {
                for (Object id : list) {
                    if (id != null) reviewed.add(String.valueOf(id));
                }
            }
            long started = longValue(d.get("startedAt"), e.at());
            if (started > st.lastReviewAt) st.lastReviewAt = started;
            LocalDate day = Instant.ofEpochMilli(started)
                .atZone(clock.getZone()).toLocalDate();
            if (!day.equals(st.reviewDay)) {
                st.reviewDay = day;
                st.reviewsToday = 0;
            }
            st.reviewsToday++;
        }
        for (var event : events) {
            if (!reviewed.contains(event.eventId())) st.pending.add(event);
        }
        if (st.reviewDay == null) st.reviewDay =
            Instant.ofEpochMilli(clock.millis()).atZone(clock.getZone()).toLocalDate();
    }

    /**
     * 启动恢复：遍历所有账户，从事件流重建未复核 pending，并给非空且未在跑复核的
     * 账户安排合并窗口后的 flush。可重复调用（已加载状态不会被二次填充）。
     */
    public void resumePending() {
        if (accounts == null) return;
        for (var account : accounts.list()) {
            if (account == null || account.accountId() == null
                    || account.accountId().isBlank()) continue;
            String accountId = account.accountId();
            var st = state(accountId);
            synchronized (st.lock) {
                load(st, accountId);
                if (st.running || st.pending.isEmpty()) continue;
                scheduleLocked(st, accountId, mergeWindowMs);
            }
        }
    }

    /** 供 `GET /api/watch`：只读快照，不触发扫描/复核。 */
    public Map<String, Object> snapshot(String accountId) {
        if (accountId == null) return Map.of();
        var st = state(accountId);
        synchronized (st.lock) {
            load(st, accountId);
            var events = new ArrayList<Map<String, Object>>();
            var reviews = new ArrayList<Map<String, Object>>();
            for (var e : sessions.events(accountId, SESSION_ID)) {
                if (SessionEventType.WATCH_EVENT.type().equals(e.type())) {
                    events.add(new LinkedHashMap<>(e.data()));
                } else if (SessionEventType.WATCH_REVIEW.type().equals(e.type())) {
                    reviews.add(new LinkedHashMap<>(e.data()));
                }
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("sessionId", SESSION_ID);
            m.put("pending", st.pending.size());
            m.put("running", st.running);
            m.put("reviewsToday", st.reviewsToday);
            m.put("maxReviewsPerDay", maxReviewsPerDay);
            m.put("lastReviewAt", st.lastReviewAt > 0
                ? Instant.ofEpochMilli(st.lastReviewAt).toString() : "");
            m.put("events", tail(events, 20));
            m.put("reviews", tail(reviews, 5));
            return Map.copyOf(m);
        }
    }

    private SessionRecorder recorder(String accountId) {
        return new SessionRecorder(sessions, accountId, SESSION_ID, e -> {
            if (hub != null) hub.publish(accountId, SESSION_ID, e);
        });
    }

    private static <T> List<T> tail(List<T> list, int max) {
        int from = Math.max(0, list.size() - max);
        return List.copyOf(list.subList(from, list.size()));
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long longValue(Object value, long fallback) {
        if (value instanceof Number n) return n.longValue();
        try { return value == null ? fallback : Long.parseLong(String.valueOf(value)); }
        catch (NumberFormatException e) { return fallback; }
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    private static final class AccountState {
        final Object lock = new Object();
        final Set<String> seen = new HashSet<>();
        final ArrayDeque<WatchEvent> pending = new ArrayDeque<>();
        boolean loaded;
        boolean running;
        long lastReviewAt;
        LocalDate reviewDay;
        int reviewsToday;
        ScheduledFuture<?> scheduled;
    }
}
