package com.jujin.agent.quant.score;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyPlugin;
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

    @Inject
    public BatchScoringService(@Inject("homeDir") Path homeDir, BatchScoreEngine scoreEngine,
                                  RecommendationService recommendationService,
                                  List<StrategyPlugin> plugins) {
        this.homeDir = homeDir;
        this.scoreEngine = scoreEngine;
        this.recommendationService = recommendationService;
        this.plugins = plugins;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 是否正在运行。 */
    public boolean isRunning() { return running.get(); }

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

    /** 取消运行中的批量评分。 */
    public void cancel() { cancelled = true; }

    /**
     * 触发一次全量批量评分。返回本次运行结果。
     */
    public BatchRunStatus run() {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Batch diagnosis already running");
            return lastStatus != null ? lastStatus
                : new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
        }
        cancelled = false;
        try {
            return executeRun();
        } finally {
            running.set(false);
        }
    }

    /** 获取最近一次运行的状态。 */
    public BatchRunStatus getLastStatus() {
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
                .map(this::parseScoreLine)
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
        if (cancelled) {
            lastStatus = new BatchRunStatus(today, "cancelled", scores.size(), 0, List.of());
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
     * <p>历史缺陷：这里按字符串列 case，{@code pullback}/{@code aigu-base}/
     * {@code aigu-nhb} 落到 default 分支 —— **完全不筛**，而排序那边又把它们当
     * valueScore，于是这三个策略既没筛也没按自己的分排，返回的是一份"看起来正常、
     * 实际口径错误"的榜单。现改为按插件声明的槽位（{@link ScoreSlot}）分流。
     *
     * <p>未知策略保持原行为（不过滤），而不是默默套用 value 口径 —— 让调用方自己
     * 看得出"这个 id 没被识别"。
     */
    // 包内可见（而非 private）：这是"策略 → 筛选口径"的唯一落点，必须有测试盯着。
    // 历史缺陷正是它把 pullback/aigu-base/aigu-nhb 落进 default 分支**完全不筛**。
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
            // aigu 系（aigu / aigu-base / aigu-nhb / pullback）同一口径：
            // 四者共用因子权重与槽位，只有买入门控不同 —— 门控在回测/选股里生效，
            // 这里的批量评分只做"综合分不低于中性值"这一道。
            case AIGU -> scores.stream()
                .filter(s -> s.aiguScore() >= 50)
                .collect(Collectors.toList());
        };
    }

    private StockScore parseScoreLine(String json) {
        try {
            var obj = JsonUtils.parseObject(json);
            var code = nvl(obj.getString("code"), "");
            var name = nvl(obj.getString("name"), "");
            var industry = nvl(obj.getString("industry"), "");
            double ts = ndv(obj.getDouble("techScore"));
            double fs = ndv(obj.getDouble("fundamentalScore"));
            double ss = ndv(obj.getDouble("sentimentScore"));
            double fls = ndv(obj.getDouble("flowScore"));
            // 兼容新旧格式
            double vs = ndv(obj.getDouble("valueScore"));
            double ms = ndv(obj.getDouble("momentumScore"));
            double grs = ndv(obj.getDouble("garpScore"));
            // 旧格式没有风格分时，从旧 compositeScore 推算；旧 growthScore 合并到 garp
            if (vs == 0 && ms == 0 && grs == 0) {
                double old = ndv(obj.getDouble("compositeScore"));
                vs = ms = grs = old > 0 ? old : 50;
            }
            // 旧 growthScore 也合并到 garp
            if (grs == 0) grs = ndv(obj.getDouble("growthScore"));
            double ags = ndv(obj.getDouble("aiguScore"));
            double vals = ndv(obj.getDouble("valuationScore"));
            // 艾古四字段与回测 parseScoreJson 同口径解析（旧实现写死 10/50/50/50，
            // 下游读 bearStrike≥60 退出永不触发）；roadmapStage=0 是真实出货信号，
            // 只有字段缺失才回退 10
            double bs = ndv(obj.getDouble("bearStrike"));
            double cs = ndv(obj.getDouble("counterStrike"));
            double cz = ndv(obj.getDouble("consolZone"));
            Double rs = obj.getDouble("roadmapStage");
            // 形态三件套（旧文件无 → 0，即"无基座"，形态门控不通过）
            double ab = ndv(obj.getDouble("aiguBase"));
            double abr = ndv(obj.getDouble("aiguBear"));
            double ast = ndv(obj.getDouble("aiguStrike"));
            double apb = ndv(obj.getDouble("aiguPullback"));
            return new StockScore(code, name, industry, ts, fs, ss, fls, vs, ms, grs, ags, vals,
                rs != null ? rs : 10, bs, cs, cz, ab, abr, ast, apb);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }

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
