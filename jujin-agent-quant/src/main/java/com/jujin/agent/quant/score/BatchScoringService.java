package com.jujin.agent.quant.score;

import com.jujin.agent.storage.StoragePaths;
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

/**
 * 批量评分服务 — 全量A股量化评分 + 结果存储 + 查询。
 *
 * <p>两阶段：
 * <ol>
 *   <li>全量评分（无 LLM，5534 只纯计算）</li>
 *   <li>可选：top N 生成荐股清单（{@link RecommendationService}）</li>
 * </ol>
 *
 * <p>结果保存到 {@code diagnosis/batch/{date}/} 目录，支持定时调度。
 * 注意：LLM 诊股编排在 app 层（/api/analysis/batch/{market}），本服务只做量化部分。
 */
public final class BatchScoringService {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoringService.class);

    private final BatchScoreEngine scoreEngine;
    private final RecommendationService recommendationService;
    private final Path homeDir;
    /** 注册的策略插件（查询排序后处理与回测同一路径；缺失时回退原始分）。 */
    private final List<StrategyPlugin> plugins;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;

    private volatile BatchRunStatus lastStatus;
    private final JobStore jobs;
    private volatile String currentJobId;
    /** 共享状态的只读缓存：按 job id + updatedAt 失效，避免 SSE 每 2s 重解析全量评分文件。 */
    private volatile String sharedKey;
    private volatile BatchRunStatus sharedStatus;

    public BatchScoringService(@Inject("homeDir") Path homeDir, BatchScoreEngine scoreEngine,
                                  RecommendationService recommendationService,
                                  List<StrategyPlugin> plugins) {
        this(homeDir, scoreEngine, recommendationService, plugins, null);
    }

    @Inject
    public BatchScoringService(@Inject("homeDir") Path homeDir, BatchScoreEngine scoreEngine,
                               RecommendationService recommendationService,
                               List<StrategyPlugin> plugins, JobStore jobs) {
        this.homeDir = homeDir;
        this.scoreEngine = scoreEngine;
        this.recommendationService = recommendationService;
        this.plugins = plugins;
        this.jobs = jobs;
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
        Path dir = homeDir.resolve("outputs/batch");
        if (!Files.isDirectory(dir)) return null;
        try (var stream = Files.list(dir)) {
            return stream
                .filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .filter(n -> n.matches("\\d{4}-\\d{2}-\\d{2}"))
                .map(LocalDate::parse)
                .filter(d -> date == null || !d.isAfter(date))
                .filter(d -> Files.exists(scoresFile(d)))
                .max(Comparator.naturalOrder())
                .orElse(null);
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
                : new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
        }
        cancelled = false;
        currentJobId = "batch-" + System.currentTimeMillis();
        persist(new BatchRunStatus(LocalDate.now(), "running", 0, 0, List.of()));
        try {
            return executeRun();
        } catch (RuntimeException e) {
            persist(new BatchRunStatus(LocalDate.now(), "failed", 0, 0, List.of()));
            throw e;
        } finally {
            running.set(false);
            currentJobId = null;
        }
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
        var file = scoresFile(date);
        if (!Files.exists(file)) return List.of();

        try {
            var all = Files.readAllLines(file).stream()
                .map(String::strip)
                .filter(l -> !l.isBlank())
                .map(StockScoreJson::parse)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

            if (strategy != null && !strategy.isBlank())
                all = filterByStrategy(all, strategy);

            var strat = strategy != null ? strategy : "value";
            // 策略后处理与回测同一路径（如 value 行业标准化）：在排序用的副本分上
            // 执行，落库原始分不动（与回测"持久化原始分、排序用后处理分"一致）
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

        } catch (IOException e) {
            LOG.warn("Failed to query scores for {}: {}", date, e.getMessage());
            return List.of();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private BatchRunStatus executeRun() {
        LocalDate today = LocalDate.now();
        LOG.info("Batch scoring run started for {}", today);

        var scores = scoreEngine.scoreAll(0);
        if (cancelled || (jobs != null && currentJobId != null && jobs.isCancelled(currentJobId))) {
            lastStatus = new BatchRunStatus(today, "cancelled", scores.size(), 0, List.of());
            persist(lastStatus);
            return lastStatus;
        }

        // 持久化
        try {
            Files.createDirectories(batchDir(today));
            var sb = new StringBuilder(scores.size() * 120);
            for (var s : scores)
                sb.append(JsonUtils.toJson(s.toJson())).append('\n');
            Files.writeString(scoresFile(today), sb.toString());

            // 更新 latest 符号链接
            updateLatest(today);

        } catch (IOException e) {
            LOG.error("Failed to persist batch scores: {}", e.getMessage());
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
        var link = latestLink();
        if (!Files.exists(link)) {
            // 可能没有软链，直接查今天
            var today = LocalDate.now();
            var todayScores = queryScores(today, 5, null);
            int total = countScores(today);
            if (total > 0)
                return new BatchRunStatus(today, "completed",
                    total, todayScores.size(), todayScores);
            return new BatchRunStatus(today, "idle", 0, 0, List.of());
        }
        try {
            var target = Files.readSymbolicLink(link);
            var date = LocalDate.parse(target.toString());
            var top = queryScores(date, 5, null);
            int total = countScores(date);
            if (total == 0) {
                // 软链还在但评分文件缺失/为空：不要报告 completed + 0，
                // 这会让 UI 显示“全量评分共 0 只”。
                return new BatchRunStatus(date, "idle", 0, 0, List.of());
            }
            return new BatchRunStatus(date, "completed", total, top.size(), top);
        } catch (Exception e) {
            return new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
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

    private Path batchDir(LocalDate date) {
        return homeDir.resolve("outputs/batch/" + date);
    }

    private Path scoresFile(LocalDate date) {
        return batchDir(date).resolve("scores.jsonl");
    }

    /** 统计落盘的评分条数；用于重启后恢复真实的 totalScored，而不是硬编码 0。 */
    private int countScores(LocalDate date) {
        var file = scoresFile(date);
        if (!Files.exists(file)) return 0;
        try (var lines = Files.lines(file)) {
            return (int) Math.min(Integer.MAX_VALUE,
                lines.map(String::strip).filter(line -> !line.isBlank()).count());
        } catch (IOException e) {
            LOG.warn("Failed to count batch scores for {}: {}", date, e.getMessage());
            return 0;
        }
    }

    private Path latestLink() {
        return homeDir.resolve(StoragePaths.OUTPUTS_BATCH).resolve("latest");
    }

    private void updateLatest(LocalDate date) throws IOException {
        var link = latestLink();
        var dir = batchDir(date);
        Files.createDirectories(link.getParent());
        if (Files.exists(link)) Files.delete(link);
        Files.createSymbolicLink(link, dir.getFileName());
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 一次批量运行的摘要。 */
    private void persist(BatchRunStatus status) {
        if (jobs == null || currentJobId == null) return;
        var data = new LinkedHashMap<String, Object>();
        data.put("date", status.date().toString());
        data.put("totalScored", status.totalScored());
        data.put("topCount", status.topCount());
        String state = "running".equals(status.status()) ? JobStore.RUNNING
            : "completed".equals(status.status()) ? JobStore.DONE
            : "cancelled".equals(status.status()) ? JobStore.CANCELLED : JobStore.FAILED;
        jobs.save(new JobStore.Job(currentJobId, "batch-score", state, 0,
            status.status(), data, System.currentTimeMillis(), 0));
    }

    private BatchRunStatus fromJob(JobStore.Job job) {
        var d = job.data();
        LocalDate date;
        try {
            date = LocalDate.parse(String.valueOf(d.getOrDefault("date", LocalDate.now().toString())));
        } catch (RuntimeException e) {
            date = LocalDate.now();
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
