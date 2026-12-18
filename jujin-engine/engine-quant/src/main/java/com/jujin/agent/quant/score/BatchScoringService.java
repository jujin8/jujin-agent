package com.jujin.agent.quant.score;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.contract.StockScoreJson;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;

/**
 * 批量评分服务 — 全量A股量化评分 + 结果存储 + 查询。
 *
 * <p>两阶段：
 * <ol>
 *   <li>全量评分（无 LLM，5534 只纯计算）</li>
 *   <li>可选：top N 生成荐股清单（{@link RecommendationService}）</li>
 * </ol>
 *
 * <p>结果由 {@link BatchScoreRepository} 持久化：local 为
 * {@code outputs/batch/<date>/scores.jsonl}，cloud 为共享对象存储；
 * 构造评分/查询逻辑仍只有这一份。支持定时调度和 durable Worker。
 */
public final class BatchScoringService {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoringService.class);
    public static final String KIND = "batch-score";

    private final BatchScoreEngine scoreEngine;
    private final RecommendationService recommendationService;
    private final BatchScoreRepository scores;
    /** 注册的策略插件（查询排序后处理与回测同一路径；缺失时回退原始分）。 */
    private final List<StrategyPlugin> plugins;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;

    private volatile BatchRunStatus lastStatus;
    private final JobStore jobs;
    private final JobStoreSubmissionPort submissions;
    private volatile String currentJobId;
    /** 共享状态的只读缓存：按 job id + updatedAt 失效，避免 SSE 每 2s 重解析全量评分文件。 */
    private volatile String sharedKey;
    private volatile BatchRunStatus sharedStatus;

    public BatchScoringService(BatchScoreRepository scores, BatchScoreEngine scoreEngine,
                               RecommendationService recommendationService,
                               List<StrategyPlugin> plugins) {
        this(scores, scoreEngine, recommendationService, plugins, null,
            JobStoreSubmissionPort.INLINE);
    }

    public BatchScoringService(BatchScoreRepository scores, BatchScoreEngine scoreEngine,
                               RecommendationService recommendationService,
                               List<StrategyPlugin> plugins, JobStore jobs) {
        this(scores, scoreEngine, recommendationService, plugins, jobs,
            JobStoreSubmissionPort.INLINE);
    }

    @Inject
    public BatchScoringService(BatchScoreRepository scores, BatchScoreEngine scoreEngine,
                               RecommendationService recommendationService,
                               List<StrategyPlugin> plugins, JobStore jobs,
                               JobStoreSubmissionPort submissions) {
        this.scores = scores == null ? new NoopBatchScoreRepository() : scores;
        this.scoreEngine = scoreEngine;
        this.recommendationService = recommendationService;
        this.plugins = plugins;
        this.jobs = jobs;
        this.submissions = submissions == null ? JobStoreSubmissionPort.INLINE : submissions;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 是否正在运行 —— 本副本在跑，或共享 job 状态里还有 RUNNING（其他副本在跑）。 */
    public boolean isRunning() {
        return running.get() || (jobs != null && jobs.running("batch-score").isPresent());
    }

    /** 已注册策略 id（供 HTTP 层生成"可选值"错误信息）。 */
    public List<String> strategyIds() {
        return plugins == null ? List.of() : plugins.stream().map(StrategyPlugin::id).toList();
    }

    /** 业务 id 是否对应已注册策略；只做 canonical 归一，不接受历史别名。 */
    public boolean knowsStrategy(String strategyId) {
        if (strategyId == null || strategyId.isBlank()) return true;
        String canonical = StrategyPlugin.canonicalId(strategyId);
        return plugins != null && plugins.stream().anyMatch(p -> p.id().equals(canonical));
    }

    /**
     * 最近一次有 {@code scores.jsonl} 的日期；没有返回 null。
     *
     * <p>给 agent 的 screen_stocks 评分查询做默认日期 —— 让"查评分"不必先知道哪天跑过批量评分。
     * 只读目录，不触发评分，也不猜"今天应该有"。
     */
    public LocalDate latestScoreDate() {
        return latestScoreDateOnOrBefore(null);
    }

    /**
     * 不晚于 {@code date} 的最近一次评分日期；date 为 null 等价于 {@link #latestScoreDate()}。
     *
     * <p>给"历史日期上的板块/个股分析"用：不能拿未来日期的评分回填过去，
     * 又不能因为当天没跑评分就整段不给分，所以取该日之前最近的一份。
     */
    public LocalDate latestScoreDateOnOrBefore(LocalDate date) {
        try {
            return scores.latestDateOnOrBefore(date).orElse(null);
        } catch (IOException e) {
            LOG.warn("Failed to list batch score dates: {}", e.getMessage());
            return null;
        }
    }

    /** 取消运行中的批量评分。 */
    public void cancel() {
        cancelled = true;
        String jobId = currentJobId;
        if (jobs != null && jobId == null) {
            jobId = jobs.cancellable("batch-score").map(JobStore.Job::id).orElse(null);
        }
        if (jobs != null && jobId != null) jobs.cancel(jobId, "已取消：用户主动停止");
    }

    /**
     * 触发一次全量批量评分。返回本次运行结果。
     */
    public BatchRunStatus run() {
        if (jobs != null) {
            var other = jobs.running("batch-score").orElse(null);
            if (other != null) {
                LOG.warn("批量评分已在运行（job={}），本次跳过", other.id());
                return getLastStatus();
            }
        }
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Batch diagnosis already running");
            return lastStatus != null ? lastStatus
                : new BatchRunStatus(MarketTime.today(), "idle", 0, 0, List.of());
        }
        cancelled = false;
        currentJobId = "batch-" + System.currentTimeMillis();
        try {
            persist(new BatchRunStatus(MarketTime.today(), "running", 0, 0, List.of()));
            return executeRun();
        } catch (RuntimeException e) {
            try {
                persist(new BatchRunStatus(MarketTime.today(), "failed", 0, 0, List.of()));
            } catch (RuntimeException pe) {
                LOG.warn("Persist failed batch status failed: {}", pe.getMessage());
            }
            throw e;
        } finally {
            running.set(false);
            currentJobId = null;
        }
    }

    /**
     * Cloud HTTP/工具入口：先把 batch job 原子写入 JobStore + queue，再由 Worker 执行。
     * local 默认 submissions=INLINE，仍回退到本进程后台线程。
     */
    public BatchRunStatus submit(String accountId) {
        if (isRunning()) return getLastStatus();
        String jobId = "batch-" + System.currentTimeMillis();
        LocalDate today = MarketTime.today();
        var initial = new BatchRunStatus(today, "running", 0, 0, List.of());
        var job = jobFor(jobId, initial);

        if (submissions.durable()) {
            try {
                var stored = submissions.submit(new JobStoreSubmissionPort.Submission(
                    job, accountId == null ? "system" : accountId, Map.of()));
                if (stored.isEmpty()) {
                    throw new IllegalStateException("durable queue 未返回已提交状态");
                }
                lastStatus = initial;
                return initial;
            } catch (RuntimeException e) {
                LOG.error("Batch scoring atomic enqueue failed jobId={}: {}", jobId, e.toString());
                throw new IllegalStateException("批量评分排队失败：" + e.getMessage(), e);
            }
        }

        if (!running.compareAndSet(false, true)) return getLastStatus();
        currentJobId = jobId;
        cancelled = false;
        lastStatus = initial;
        try {
            persist(initial);
            Thread.ofVirtual().name("batch-score-" + jobId).start(() -> {
                try {
                    executeRun();
                } catch (Throwable t) {
                    LOG.error("[batch] 后台评分异常终止 job={}", jobId, t);
                    try {
                        markFailedIfActive(jobId, t.toString());
                    } catch (RuntimeException pe) {
                        LOG.warn("Mark batch failed status failed: {}", pe.getMessage());
                    }
                } finally {
                    running.set(false);
                    currentJobId = null;
                }
            });
        } catch (RuntimeException | Error e) {
            running.set(false);
            currentJobId = null;
            lastStatus = new BatchRunStatus(today, "failed", 0, 0, List.of());
            throw e;
        }
        return initial;
    }

    /** durable runner 领取 batch-score job 后调用（当前 cloud runner 尚未注册该 handler）。 */
    public void executeQueued(String jobId) {
        if (jobId == null || jobId.isBlank()) throw new IllegalArgumentException("jobId 不得为空");
        var shared = jobs == null ? null : jobs.get(jobId).orElse(null);
        if (shared != null && shared.terminal()) return;
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("批量评分已有任务在运行");
        }
        currentJobId = jobId;
        cancelled = false;
        try {
            persist(new BatchRunStatus(MarketTime.today(), "running", 0, 0, List.of()));
            executeRun();
        } catch (RuntimeException e) {
            lastStatus = new BatchRunStatus(MarketTime.today(), "failed", 0, 0, List.of());
            try {
                persist(lastStatus);
            } catch (RuntimeException pe) {
                LOG.warn("Persist failed batch status failed: {}", pe.getMessage());
            }
            throw e;
        } finally {
            running.set(false);
            currentJobId = null;
        }
    }

    /** Worker 达到重试上限时落共享失败终态。 */
    public void markFailedIfActive(String jobId, String reason) {
        if (jobs == null || jobId == null) return;
        var current = jobs.get(jobId).orElse(null);
        if (current == null || current.terminal()) return;
        var failed = new BatchRunStatus(MarketTime.today(), "failed", 0, 0, List.of());
        jobs.save(new JobStore.Job(jobId, KIND, JobStore.FAILED, 0,
            reason, failedData(failed), System.currentTimeMillis(), 0));
        lastStatus = failed;
    }

    private JobStore.Job jobFor(String jobId, BatchRunStatus status) {
        String state = "running".equals(status.status()) ? JobStore.RUNNING
            : "completed".equals(status.status()) ? JobStore.DONE
            : "cancelled".equals(status.status()) ? JobStore.CANCELLED : JobStore.FAILED;
        return new JobStore.Job(jobId, KIND, state, 0, status.status(),
            failedData(status), System.currentTimeMillis(), 0);
    }

    private Map<String, Object> failedData(BatchRunStatus status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("date", status.date().toString());
        data.put("totalScored", status.totalScored());
        data.put("topCount", status.topCount());
        return data;
    }

    /**
     * 获取最近一次运行的状态。
     *
     * <p>优先读共享 job 状态：本副本的 {@code lastStatus} 只代表"本副本上一次跑的结果"，
     * 多副本下另一次运行可能更新，先返回本地旧值就是"查询落到别的副本就看不到"。
     */
    public BatchRunStatus getLastStatus() {
        if (jobs != null) {
            var job = jobs.latest("batch-score").orElse(null);
            if (job != null) {
                String key = job.id() + "@" + job.updatedAt();
                if (!key.equals(sharedKey) || sharedStatus == null) {
                    sharedStatus = fromJob(job);
                    sharedKey = key;
                }
                return sharedStatus;
            }
        }
        if (lastStatus != null) return lastStatus;
        return loadLatest();
    }

    /**
     * 查询指定日期的评分结果。
     *
     * @param date     日期
     * @param topN     返回前 N 名（0 = 全部）
     * @param strategy 策略筛选: "value"|"momentum"|"garp"|null
     */
    public List<StockScore> queryScores(LocalDate date, int topN, String strategy) {
        List<StockScore> all;
        try {
            all = new ArrayList<>(scores.read(date));
        } catch (IOException e) {
            LOG.warn("Failed to query scores for {}: {}", date, e.getMessage());
            return List.of();
        }
        if (all.isEmpty()) return List.of();
        if (strategy != null && !strategy.isBlank()) all = filterByStrategy(all, strategy);

        var strat = strategy != null ? strategy : "value";
        var scored = new java.util.ArrayList<java.util.Map.Entry<StockScore, Double>>(all.size());
        for (var s : all) scored.add(new java.util.AbstractMap.SimpleEntry<>(s, s.compositeFor(strat)));
        if (plugins != null) {
            for (var p : plugins) {
                if (p.id().equalsIgnoreCase(strat)) {
                    try { p.postProcess(scored); }
                    catch (Exception e) { LOG.warn("postProcess failed for {}: {}", strat, e.getMessage()); }
                    break;
                }
            }
        }
        scored.sort((a, b) -> {
            int cmp = Double.compare(b.getValue(), a.getValue());
            return cmp != 0 ? cmp : a.getKey().code().compareTo(b.getKey().code());
        });
        var sorted = new java.util.ArrayList<StockScore>(scored.size());
        for (var e : scored) sorted.add(e.getKey());
        all = sorted;
        if (topN > 0 && all.size() > topN) all = new java.util.ArrayList<>(all.subList(0, topN));
        return all;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private BatchRunStatus executeRun() {
        LocalDate today = MarketTime.today();
        LOG.info("Batch scoring run started for {}", today);

        var scores = scoreEngine.scoreAll(0);
        if (cancelled || (jobs != null && currentJobId != null && jobs.isCancelled(currentJobId))) {
            lastStatus = new BatchRunStatus(today, "cancelled", scores.size(), 0, List.of());
            persist(lastStatus);
            return lastStatus;
        }

        // 持久化：local 文件 / cloud 共享对象存储由 BatchScoreRepository 适配。
        try {
            this.scores.write(today, scores);
        } catch (IOException e) {
            LOG.error("Failed to persist batch scores: {}", e.getMessage());
            throw new IllegalStateException("批量评分结果写入失败: " + e.getMessage(), e);
        }

        // 自动生成荐股
        try {
            recommendationService.generate(scores);
            LOG.info("Recommendations generated from batch scores");
        } catch (Exception e) {
            LOG.warn("Failed to generate recommendations: {}", e.getMessage());
        }

        // Top 100 (用于快速预览)
        int limit = Math.min(100, scores.size());
        var topPreview = scores.subList(0, limit);

        lastStatus = new BatchRunStatus(today, "completed", scores.size(), limit, topPreview);
        persist(lastStatus);
        LOG.info("Batch scoring done: {} stocks scored, top {}", scores.size(), limit);
        return lastStatus;
    }

    private BatchRunStatus loadLatest() {
        try {
            var latest = scores.latestDateOnOrBefore(null);
            if (latest.isPresent()) {
                var date = latest.get();
                var top = queryScores(date, 5, null);
                int total = scores.count(date);
                if (total > 0) {
                    return new BatchRunStatus(date, "completed", total, top.size(), top);
                }
            }
            var today = MarketTime.today();
            var todayScores = queryScores(today, 5, null);
            int total = scores.count(today);
            if (total > 0) {
                return new BatchRunStatus(today, "completed", total, todayScores.size(), todayScores);
            }
            return new BatchRunStatus(today, "idle", 0, 0, List.of());
        } catch (IOException e) {
            return new BatchRunStatus(MarketTime.today(), "idle", 0, 0, List.of());
        }
    }

    /**
     * 按策略筛选候选池。
     *
     * <p>历史缺陷：这里按字符串列 case，未知 aigu 变体落到 default 分支
     * —— **完全不筛**，而排序那边又把它们当
     * valueScore，于是这三个策略既没筛也没按自己的分排，返回的是一份"看起来正常、
     * 实际口径错误"的榜单。现改为按插件声明的槽位（{@link ScoreSlot}）分流。
     *
     * <p>未知策略保持原行为（不过滤），而不是默默套用 value 口径 —— 让调用方自己
     * 看得出"这个 id 没被识别"。
     */
    // 包内可见（而非 private）：这是"策略 → 筛选口径"的唯一落点，必须有测试盯着。
    // 历史缺陷正是它把未知 aigu 变体落进 default 分支**完全不筛**。
    List<StockScore> filterByStrategy(List<StockScore> scores, String strategy) {
        var slot = ScoreSlot.ofId(strategy);
        if (slot.isEmpty()) return scores;
        return switch (slot.get()) {
            // 各策略筛选: 用该策略排名的 top 40% + 核心维度分不低于数据缺失中性值
            case VALUE -> scores.stream()
                .filter(s -> s.fundamentalScore() >= 40)   // 有基本面数据或数据缺失中性
                .filter(s -> s.valueScore() >= 45)
                .collect(Collectors.toList());
            case MOMENTUM -> scores.stream()
                .filter(s -> s.techScore() >= 55)          // 动量必须技术面明显偏强
                .filter(s -> s.momentumScore() >= 50)
                .collect(Collectors.toList());
            case GARP -> scores.stream()
                .filter(s -> s.fundamentalScore() >= 40 && s.techScore() >= 40)
                .filter(s -> s.garpScore() >= 50)
                .collect(Collectors.toList());
            // aigu 系同一槽位口径：综合分不低于中性值。
            // 这里的批量评分只做"综合分不低于中性值"这一道。
            case AIGU -> scores.stream()
                .filter(s -> s.aiguScore() >= 50)
                .collect(Collectors.toList());
        };
    }

    // ═══════════════════════════════════════════════════════════════
    // 文件路径
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 一次批量运行的摘要。 */
    private void persist(BatchRunStatus status) {
        if (jobs == null || currentJobId == null) return;
        jobs.save(jobFor(currentJobId, status));
    }

    private BatchRunStatus fromJob(JobStore.Job job) {
        var d = job.data();
        LocalDate date;
        try {
            date = LocalDate.parse(String.valueOf(d.getOrDefault("date", MarketTime.today().toString())));
        } catch (RuntimeException e) {
            date = MarketTime.today();
        }
        int total = d.get("totalScored") instanceof Number n ? n.intValue() : 0;
        int top = d.get("topCount") instanceof Number n ? n.intValue() : 0;
        String status = switch (job.state()) {
            case JobStore.DONE -> "completed";
            case JobStore.RUNNING -> "running";
            case JobStore.CANCELLED -> "cancelled";
            default -> "failed";
        };
        var scores = top > 0 ? queryScores(date, top, null) : List.<StockScore>of();
        return new BatchRunStatus(date, status, total, scores.size(), scores);
    }

    public record BatchRunStatus(
            LocalDate date,
            String status,
            int totalScored,
            int topCount,
            List<StockScore> topScores
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("status", status);
            m.put("totalScored", totalScored);
            m.put("topCount", topCount);
            m.put("topScores", topScores.stream().map(StockScore::toJson).toList());
            return m;
        }
    }
}
