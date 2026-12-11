package com.jujin.agent.local.market.collect;

import com.jujin.agent.storage.KLineBar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 单窗口、代码内层的 K 线回填执行器。
 *
 * <p>与数据源解耦：{@link Fetcher} 负责“取一个窗口”，{@link Sink} 负责写库；
 * 生产由 {@code DataBackfillService} 接 Tencent 严格拉取 + {@code KlineStore}，
 * 测试用假实现即可覆盖断点、空历史、退避和暂停语义。
 *
 * <p>代码按小批并发（默认 1，服务层用 4）；断点按批内代码顺序推进，最多重做一批。
 */
public final class KlineWindowBackfill {

    private static final Logger LOG = LoggerFactory.getLogger(KlineWindowBackfill.class);

    /** 单个代码失败后的总尝试次数（含第一次）。 */
    static final int MAX_ATTEMPTS = 3;
    /** 连续网络错误达到该值就暂停，避免离线时把全市场都标成失败。 */
    static final int MAX_CONSECUTIVE_NETWORK_ERRORS = 8;
    /** errors 最多保留的条数。 */
    static final int MAX_ERRORS = 20;

    @FunctionalInterface
    public interface Fetcher {
        /** 空列表 = 该窗口确实没有历史（不是错误）。 */
        List<? extends KLineBar> fetch(String code, LocalDate start, LocalDate end) throws Exception;
    }

    @FunctionalInterface
    public interface Sink {
        void upsert(String code, List<? extends KLineBar> bars) throws Exception;
    }

    /** 进度落盘/取消检查；由 DataBackfillService 实现。 */
    public interface Control {
        boolean cancelled();
        void save(boolean force);
    }

    /** 失败退避的睡眠口；生产走线程睡眠，测试可注入无等待实现。 */
    @FunctionalInterface
    interface Backoff {
        void pause(long millis) throws InterruptedException;
    }

    public enum Outcome { DONE, PAUSED, CANCELLED }

    private KlineWindowBackfill() {}

    public static Outcome run(List<String> codes, KlineWindowProgress p,
                              Fetcher fetcher, Sink sink, Control control,
                              long throttleMs) {
        return run(codes, p, fetcher, sink, control, throttleMs, 1, Thread::sleep);
    }

    /**
     * @param parallelism 同一批并发请求数；1 = 严格串行
     */
    public static Outcome run(List<String> codes, KlineWindowProgress p,
                              Fetcher fetcher, Sink sink, Control control,
                              long throttleMs, int parallelism) {
        return run(codes, p, fetcher, sink, control, throttleMs, parallelism, Thread::sleep);
    }

    /**
     * 可注入退避睡眠的版本（测试用）。
     *
     * <p>生产行为的重试次数/退避时长不变；测试只需把等待换掉，避免用真实 1s/3s
     * 退避把一次全量测试拖成几分钟。
     */
    static Outcome run(List<String> codes, KlineWindowProgress p,
                       Fetcher fetcher, Sink sink, Control control,
                       long throttleMs, int parallelism, Backoff backoff) {
        if (codes == null || codes.isEmpty()) {
            p.status = "done";
            control.save(true);
            return Outcome.DONE;
        }
        if (p.done()) return Outcome.DONE;

        p.total = codes.size();
        int index = resumeIndex(codes, p);
        p.status = "running";
        control.save(true);

        int networkErrors = 0;
        long lastSave = System.nanoTime();
        int batch = Math.max(1, Math.min(parallelism, 8));
        for (int i = index; i < codes.size(); ) {
            if (control.cancelled()) {
                p.status = "cancelled";
                control.save(true);
                return Outcome.CANCELLED;
            }
            int end = Math.min(i + batch, codes.size());
            List<Result> results;
            try {
                results = runBatch(codes.subList(i, end), p, fetcher, sink, throttleMs, backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.status = "cancelled";
                control.save(true);
                return Outcome.CANCELLED;
            }

            for (int j = 0; j < results.size(); j++) {
                Result r = results.get(j);
                if (r.cancelled) {
                    p.status = "cancelled";
                    control.save(true);
                    return Outcome.CANCELLED;
                }
                if (r.ok) {
                    networkErrors = 0;
                    if (r.empty) p.skipped++;
                    else p.completed++;
                } else {
                    boolean network = r.error instanceof IOException;
                    if (network) networkErrors++;
                    else networkErrors = 0;
                    p.failed++;
                    addError(p, codes.get(i + j) + ": "
                        + (r.error == null ? "unknown" : r.error.getMessage()));
                    LOG.warn("[kline-backfill] {} {} → {} 失败（{}/{}）：{}",
                        codes.get(i + j), p.start, p.end, i + j + 1, codes.size(),
                        r.error == null ? "unknown" : r.error.getMessage());
                    if (network && networkErrors >= MAX_CONSECUTIVE_NETWORK_ERRORS) {
                        p.status = "paused";
                        p.nextIndex = i + j + 1;
                        p.cursor = codes.get(i + j);
                        control.save(true);
                        LOG.warn("[kline-backfill] 连续 {} 个网络错误，窗口 {} → {} 暂停",
                            networkErrors, p.start, p.end);
                        return Outcome.PAUSED;
                    }
                }
                p.nextIndex = i + j + 1;
                p.cursor = codes.get(i + j);
                if ((i + j + 1) % 20 == 0) {
                    control.save(false);
                }
            }
            long now = System.nanoTime();
            if (Duration.ofNanos(now - lastSave).toSeconds() >= 10) {
                control.save(false);
                lastSave = now;
            }
            i = end;
        }

        p.status = "done";
        control.save(true);
        return Outcome.DONE;
    }

    private record Result(boolean ok, boolean empty, Exception error, boolean cancelled) {
        static Result ok(boolean empty) { return new Result(true, empty, null, false); }
        static Result failed(Exception e) { return new Result(false, false, e, false); }
        static Result aborted() { return new Result(false, false, null, true); }
    }

    private static List<Result> runBatch(List<String> codes, KlineWindowProgress p,
                                          Fetcher fetcher, Sink sink, long throttleMs,
                                          Backoff backoff)
            throws InterruptedException {
        LocalDate start = LocalDate.parse(p.start);
        LocalDate end = LocalDate.parse(p.end);
        var results = new ArrayList<Result>(codes.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<Result>>(codes.size());
            for (String code : codes) {
                futures.add(executor.submit(
                    () -> fetchOne(code, start, end, fetcher, sink, throttleMs, backoff)));
            }
            for (var f : futures) {
                try {
                    results.add(f.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    results.add(Result.failed(cause instanceof Exception ex ? ex
                        : new IllegalStateException(cause)));
                }
            }
        }
        return results;
    }

    private static Result fetchOne(String code, LocalDate start, LocalDate end,
                                   Fetcher fetcher, Sink sink, long throttleMs, Backoff backoff) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                var bars = fetcher.fetch(code, start, end);
                if (bars != null && !bars.isEmpty()) sink.upsert(code, bars);
                if (throttleMs > 0) Thread.sleep(throttleMs);
                return Result.ok(bars == null || bars.isEmpty());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Result.aborted();
            } catch (Exception e) {
                last = e;
                if (attempt < MAX_ATTEMPTS) {
                    try {
                        backoff.pause(backoffMs(attempt));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return Result.aborted();
                    }
                }
            }
        }
        return Result.failed(last);
    }

    private static int resumeIndex(List<String> codes, KlineWindowProgress p) {
        if (p.cursor != null) {
            int idx = codes.indexOf(p.cursor);
            if (idx >= 0) return idx + 1;
        }
        return Math.max(0, Math.min(p.nextIndex, codes.size()));
    }

    private static void addError(KlineWindowProgress p, String error) {
        if (p.errors.size() < MAX_ERRORS) p.errors.add(error);
    }

    private static long backoffMs(int attempt) {
        return attempt == 1 ? 1_000L : 3_000L;
    }
}
