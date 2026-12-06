package com.jujin.agent.market.service;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.client.FundamentalsClient;

import com.jujin.agent.storage.db.FinDataStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基本面缓存刷新服务 — 检测并补充不完整的缓存。
 *
 * <p>在评分管道中调用，当某只股票的基本面记录 &lt; 最低要求时，
 * 触发一次异步 API 采集。内置节流机制防止 API 过载。
 */
public final class FundamentalsRefreshService implements com.jujin.agent.market.service.FundamentalsRefreshPort {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsRefreshService.class);

    private final FundamentalsClient client;
    private final FinDataStore finDataStore;

    /** 最少需要的记录数。低于此值触发刷新。 */
    private static final int MIN_RECORDS = 12;

    /** 单次批跑最大刷新数。回填期临时提高。 */
    private static final int MAX_PER_BATCH = 500;

    /** 全量回填的并发上限（踩过：500 并发被上游软限流成"返回空"）。 */
    private static final int BACKFILL_PARALLELISM =
        Integer.getInteger("jujin.fundamentals.parallelism", 8);

    /** 同一只股票两次刷新之间的最小间隔(秒)。 */
    private static final long COOLDOWN_SECONDS = 3600;

    private final AtomicInteger batchCount = new AtomicInteger(0);
    /** 全量回填的成败计数（结束时打一行汇总 —— 否则"提交了 5561 只"等于什么都没说）。 */
    private final AtomicInteger okCount = new AtomicInteger(0);
    private final AtomicInteger failCount = new AtomicInteger(0);
    private final AtomicInteger emptyCount = new AtomicInteger(0);
    private final ConcurrentHashMap<String, Instant> lastRefresh = new ConcurrentHashMap<>();

    @Inject
    public FundamentalsRefreshService(FundamentalsClient client, FinDataStore finDataStore) {
        this.client = client;
        this.finDataStore = finDataStore;
    }

    /**
     * 如果某只股票的基本面数据不足，异步触发一次刷新。
     * 调用方无需等待结果——缓存会在下次查询时自然生效。
     */
    @Override
    public void ensureFresh(String code) {
        // 节流检查
        if (batchCount.get() >= MAX_PER_BATCH) return;
        var last = lastRefresh.get(code);
        if (last != null && java.time.Duration.between(last, Instant.now()).getSeconds() < COOLDOWN_SECONDS) {
            return;
        }

        // 检查是否需要刷新
        int recordCount = finDataStore.count(code);
        if (recordCount >= MIN_RECORDS) return;
        LOG.info("Refreshing fundamentals: {} ({} records → need {})", code, recordCount, MIN_RECORDS);

        // 异步执行
        int current = batchCount.incrementAndGet();
        if (current > MAX_PER_BATCH) {
            batchCount.decrementAndGet();
            return;
        }
        lastRefresh.put(code, Instant.now());

        Thread.ofVirtual().name("fund-refresh-" + code).start(() -> fetchInto(code));
    }

    /** 重置批跑计数器(新的批量评分开始时调用)。 */
    public void resetBatch() {
        batchCount.set(0);
    }

    /**
     * 逐个提交（**背压 + 不丢码**），抽出来是为了可测。
     *
     * <p>历史缺陷两次：
     * <ol>
     *   <li>超过并发上限就 {@code return}（丢弃）→ 5,561 只只采了前 500；</li>
     *   <li>把背压加在"spawn 完立即返回"的外层 → 信号量管不到真实请求，
     *       500 并发打上游被软限流成"返回空"。</li>
     * </ol>
     * 现在：**信号量包住同步执行体**，在飞满就阻塞等待。
     *
     * @param work 每只的实际工作（同步执行）
     * @return 实际提交的只数（应恒等于 codes.size()）
     */
    public int submitAll(java.util.Collection<String> codes, java.util.function.Consumer<String> work) {
        var sem = new java.util.concurrent.Semaphore(BACKFILL_PARALLELISM);
        int submitted = 0;
        try (var exec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (String code : codes) {
                sem.acquire();                       // 在飞满 → 阻塞等待（不丢弃）
                exec.submit(() -> {
                    try {
                        batchCount.incrementAndGet();
                        work.accept(code);
                    } finally {
                        sem.release();
                    }
                });
                submitted++;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return submitted;
    }

    /**
     * 手动触发全量基本面采集 — 跳过 MIN_RECORDS 检查，
     * 用于前端"采集"按钮主动拉取。仍遵守单只股票冷却和全局上限。
     *
     * @param codes 待采集的股票代码集合
     */
    /**
     * 同步抓取并写入一只（**全量回填走它**）。
     *
     * <p>为什么不能让全量回填复用 {@code doRefresh}：后者 spawn 一个虚拟线程就返回，
     * 调用方的信号量/背压完全管不到真实请求 —— 实测导致 500 个并发一起打上游，
     * 被**软限流成"返回空"**（连 429 都没有），于是 5,561 只里只有 62 只落库。
     */
    void fetchInto(String code) {
        try {
            var stock = StockIdentity.of(code, Market.CN);
            var indicators = client.fetch(stock);
            if (!indicators.isEmpty()) {
                finDataStore.append(code, indicators);
                okCount.incrementAndGet();
                LOG.debug("Fundamentals collected: {} ({} records)", code, indicators.size());
            } else {
                emptyCount.incrementAndGet();
            }
        } catch (IOException | InterruptedException e) {
            failCount.incrementAndGet();
            LOG.warn("Fundamentals collect failed for {}: {}", code, e.getMessage());
        } catch (Exception e) {
            failCount.incrementAndGet();
            LOG.warn("Fundamentals collect error for {}: {}", code, e.getMessage());
        } finally {
            batchCount.decrementAndGet();
        }
    }

    /**
     * 全量刷新：**有背压**地逐个提交。
     *
     * <p>踩过的坑：{@code doRefresh} 在并发超过 {@code MAX_PER_BATCH} 时直接 {@code return}
     * （丢弃，不排队）。于是"全市场 5,561 只"实际只有前 ~500 只被采，日志里没有任何提示 ——
     * 一次静默的数据缺失。
     *
     * <p>这里改成：**在飞数达到上限就先等**，再提交下一个。语义从"丢"变成"慢"，
     * 而"慢"是可观察、可等待的。
     *
     * @return 实际提交的只数
     */
    @Override
    public int refreshAll(java.util.Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return 0;
        return refreshAll(new java.util.LinkedHashSet<>(codes));
    }

    public int refreshAll(Set<String> codes) {
        resetBatch();
        okCount.set(0);
        emptyCount.set(0);
        failCount.set(0);
        int submitted = 0;
        // **并发上限 8**（不是 500）：上游对高并发不是返回 429，而是**返回空结果**（软限流）。
        // 实测 500 并发出现在第 62 只之后开始大面积"请求成功但没数据"；
        // 这类失败连 429 都没有，只能靠"降低并发 + 统计空结果"发现。
        submitted = submitAll(codes, this::fetchInto);
        // 等在飞的都收尾，再报一行汇总（成功/空/失败）—— 否则"提交了 N 只"没有任何信息量
        while (batchCount.get() > 0) {
            try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        LOG.info("[fundamentals] 完成：成功 {} 只 · 上游无数据 {} 只 · 失败 {} 只（提交 {} / {}）",
            okCount.get(), emptyCount.get(), failCount.get(), submitted, codes.size());
        return submitted;
    }

    private void doRefresh(String code) {
        // 节流检查
        if (batchCount.get() >= MAX_PER_BATCH) return;
        var last = lastRefresh.get(code);
        if (last != null && java.time.Duration.between(last, Instant.now()).getSeconds() < COOLDOWN_SECONDS) {
            return;
        }

        int current = batchCount.incrementAndGet();
        if (current > MAX_PER_BATCH) {
            batchCount.decrementAndGet();
            return;
        }
        lastRefresh.put(code, Instant.now());

        Thread.ofVirtual().name("fund-refresh-" + code).start(() -> {
            try {
                var stock = StockIdentity.of(code, Market.CN);
                var indicators = client.fetch(stock);
                if (!indicators.isEmpty()) {
                    finDataStore.append(code, indicators);
                    okCount.incrementAndGet();
                    LOG.debug("Fundamentals collected: {} ({} records)", code, indicators.size());
                } else {
                    emptyCount.incrementAndGet();
                }
            } catch (IOException | InterruptedException e) {
                failCount.incrementAndGet();
                // **必须 warn**：曾经是 debug，导致全量回填静默失败（请求在发、库里没数据、日志干净）
                LOG.warn("Fundamentals collect failed for {}: {}", code, e.getMessage());
            } catch (Exception e) {
                failCount.incrementAndGet();
                LOG.warn("Fundamentals collect error for {}: {}", code, e.getMessage());
            } finally {
                batchCount.decrementAndGet();
            }
        });
    }
}
