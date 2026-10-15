package com.jujin.agent.scheduler;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.AlertService;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.TencentQuoteClient;
import com.jujin.agent.data.WebhookClient;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.SectorCollector;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.event.EventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDate;

/**
 * 常驻调度任务的业务体 — 自 AnalysisModule 的内联匿名 lambda 下沉至此。
 *
 * <p>Module 只负责 cron 注册；本类每个方法对应一个任务，依赖经 {@link Container}
 * 现取（与原实现一致）。所有异常就地消化为 WARN 日志，不打断后续步骤。
 */
public final class ScheduledTasks {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduledTasks.class);

    private ScheduledTasks() {}

    /** collect — 指数 → 全市场增量 K 线 → 漂移重采 → 板块 → 预警 → 预计算 sync。 */
    public static void collect(Container c) {
        // ── 市场上下文指数（REL_MOMENTUM/bullRelax 基准，须先于因子预计算）──
        step("collect", "index", () -> {
            int idx = c.get(DataCollector.class).collectIndexes();
            LOG.info("[collect] market indexes: {}", idx);
        });
        step("collect", "K-line", () -> {
            int n = c.get(DataCollector.class).collectAllIfStale(1);
            LOG.info("[collect] full market stale: {} bars", n);
        });
        // 复权基准失效检测：前复权数据除权后整体过期，定向重采失效股
        step("collect", "drifted recollect", () -> {
            int d = c.get(DataCollector.class).collectDrifted();
            LOG.info("[collect] drifted recollect: {} bars", d);
        });
        step("collect", "sector", () -> {
            int s = c.get(SectorCollector.class).collectAll();
            LOG.info("Auto-collected {} sector entries", s);
        });
        // ── 融资融券（日频，盘后更新）— 北向停披后资金面少数仍有信息量的维度 ──
        // 增量采集：上游一次返回近 60 日，本地已有最新日期的股票只补新行。
        step("collect", "margin", () -> {
            int n = c.get(com.jujin.agent.data.MarginCollector.class).collectAllIfStale();
            LOG.info("[collect] margin rows: {}", n);
        });
        // ── 估值历史（日频 PE/PB）— 分位因子的数据前提，越早开始积越有历史 ──
        step("collect", "valuation", () -> {
            int n = c.get(com.jujin.agent.data.ValuationCollector.class).collectAllIfStale();
            LOG.info("[collect] valuation rows: {}", n);
        });
        step("collect", "alerts check", () -> {
            var triggered = c.get(AlertService.class).check(c.get(TencentQuoteClient.class));
            for (var a : triggered) {
                c.get(EventBus.class).publish(new AgentEvent.PriceAlert(
                    a.code(), a.name(), a.direction(), a.targetPrice(),
                    "预警: " + a.name() + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice()));
                c.get(WebhookClient.class)
                    .send("价格预警: " + a.name() + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice());
            }
        });
        // ── 增量预计算：L1 数据采集 → L2 预计算 ──
        // 15:30 K 线采集完成后，K 线文件已更新到最新交易日。
        // 此时调 sync() 对比 L1/L2 日期边界，有缺口则触发 precomputeIncremental。
        // 若 L2 为空（首次初始化），sync() 会跳过并提示手动跑 fa precompute。
        // 此步完成后的 L2 数据供 17:00 batch 评分使用。
        step("collect", "precompute sync", () -> {
            var syncResult = c.get(com.jujin.agent.quant.FactorPrecomputeService.class).sync();
            if (syncResult.synced()) {
                LOG.info("[collect] precompute synced: {} → {}", syncResult.from(), syncResult.to());
            } else {
                LOG.debug("[collect] precompute sync skipped: {}", syncResult.message());
            }
        });
    }

    /** weekly-collect — 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）。 */
    public static void weeklyCollect(Container c) {
        step("weekly-collect", "K-line", () -> {
            int n = c.get(DataCollector.class).collectAll();
            LOG.info("[weekly-collect] full market recollect: {} bars", n);
            int d = c.get(DataCollector.class).collectDrifted();
            LOG.info("[weekly-collect] drifted recollect: {} bars", d);
        });
        // 一致预期按周补采（7 天 stale）— 盈利预测随研报发布调整，周级节奏；
        // 采集日序列连续后，"预期修正"类时序因子才有数据可用。
        step("weekly-collect", "consensus", () -> {
            int n = c.get(com.jujin.agent.data.ConsensusCollector.class).collectStale(7);
            LOG.info("[weekly-collect] consensus collected: {} stocks", n);
        });
        step("weekly-collect", "precompute", () -> {
            c.get(com.jujin.agent.quant.FactorPrecomputeService.class)
                .precomputeAll(LocalDate.now().minusDays(120), LocalDate.now());
            LOG.info("[weekly-collect] precompute all done");
        });
    }

    /** batch — 全市场量化评分 + 荐股。 */
    public static void batch(Container c) {
        if (com.jujin.agent.quant.backtest.BacktestEngine.hasActive()) {
            LOG.info("[batch] skipped — backtest in progress");
            return;
        }
        var bds = c.get(com.jujin.agent.quant.BatchScoringService.class);
        if (!bds.isRunning()) {
            var result = bds.run();
            LOG.info("[batch] scoring done: {} stocks", result.totalScored());
        }
    }

    /** reflect — 回顾待定记忆条目。 */
    public static void reflect(Container c) {
        try {
            c.get(com.jujin.agent.analyst.DiagnosisEngine.class).resolveAllPending();
            LOG.info("[reflect] resolved all pending entries");
        } catch (Exception e) {
            LOG.warn("[reflect] failed: {}", e.getMessage());
        }
    }

    /** cleanup — 过期检查点 / 批量输出 / 回测快照 / 节点缓存 / HTML 报告清理 + 库膨胀提示。 */
    public static void cleanup(Container c) {
        try {
            int purged = 0;
            var root = StoragePaths.ROOT;
            purged += purgeOlderThan(root.resolve(StoragePaths.RUNTIME_CHECKPOINT),
                Duration.ofDays(1), "checkpoint");
            purged += purgeOlderThan(root.resolve(StoragePaths.OUTPUTS_BATCH),
                Duration.ofDays(14), "batch-output");
            purged += purgeOlderThan(root.resolve(StoragePaths.OUTPUTS_BACKTEST),
                Duration.ofDays(14), "backtest-snapshot");
            purged += purgeOlderThan(root.resolve(StoragePaths.STORE_DIAGNOSIS_NODE_CACHE),
                Duration.ofDays(14), "node-cache");
            purged += purgeOlderThan(root.resolve(StoragePaths.STORE_DIAGNOSIS_ANALYST_CACHE),
                Duration.ofDays(14), "analyst-cache");
            // HTML 诊股报告：每次诊断一个新时间戳文件，无 TTL 会无限累积；
            // 历史结论已存 JSONL，HTML 保留 90 天供回看
            purged += purgeOlderThan(root.resolve(StoragePaths.OUTPUTS_REPORTS),
                Duration.ofDays(90), "report-html");
            LOG.info("[cleanup] purged {} stale files", purged);
            dbBloatWarn(root, c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve(com.jujin.agent.app.DbCompactHook.THRESHOLD_MB));
        } catch (Exception e) {
            LOG.warn("[cleanup] failed: {}", e.getMessage());
        }
    }

    /** H2 库空洞提示: MVStore 运行期无法在线回收, 超阈值时由下次启动的 DbCompactHook 自动收缩。 */
    private static void dbBloatWarn(java.nio.file.Path root, long thresholdMb) {
        for (var dbFile : new String[] {StoragePaths.STORE_FUNDAMENTALS + ".mv.db",
                                        StoragePaths.STORE_MARKET + ".mv.db"}) {
            var f = root.resolve(dbFile).toFile();
            if (f.exists() && f.length() > thresholdMb * 1048576L) {
                LOG.warn("[cleanup] {} 已膨胀至 {}MB(阈值 {}MB) — 下次重启将自动收缩",
                    dbFile, f.length() / 1048576, thresholdMb);
            }
        }
    }

    /**
     * 递归删除目录下超过 TTL 的文件（保留目录本身与子目录结构）。
     * 仅删文件不碰目录，避免误删仍被引用的路径。
     */
    private static int purgeOlderThan(java.nio.file.Path dir, Duration ttl, String tag) {
        if (!java.nio.file.Files.isDirectory(dir)) return 0;
        long cutoff = System.currentTimeMillis() - ttl.toMillis();
        int purged = 0;
        try (var stream = java.nio.file.Files.walk(dir)) {
            for (var p : stream.filter(java.nio.file.Files::isRegularFile).toList()) {
                try {
                    if (p.toFile().lastModified() < cutoff) {
                        java.nio.file.Files.deleteIfExists(p);
                        purged++;
                    }
                } catch (Exception e) {
                    LOG.debug("[cleanup:{}] skip {}: {}", tag, p, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("[cleanup] scan {} failed: {}", dir, e.getMessage());
        }
        return purged;
    }


    /** 单步执行 — 失败记 WARN 不打断后续步骤；中断恢复中断位。 */
    private static void step(String task, String name, Runnable r) {
        try { r.run(); }
        catch (Exception e) {
            LOG.warn("[{}] {} failed: {}", task, name, e.getMessage());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }
}
