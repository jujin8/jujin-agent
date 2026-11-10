package com.jujin.agent.scheduler;

import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.account.AlertService;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.client.WebhookClient;
import com.jujin.agent.market.collect.DataCollector;
import com.jujin.agent.market.collect.SectorCollector;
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

    /** 事件/快照表保留期（自然日）—— 与文档约定一致，改这里要同步改 data-structure.md。 */
    static final int EVENT_RETENTION_DAYS = 250;

    /** collect — 指数 → 全市场增量 K 线 → 漂移重采 → 板块 → 预警 → 预计算 sync。 */
    /**
     * 采集结束后的 L0 守门 —— 写坏了要立刻知道，而不是等回测给出错误结论。
     *
     * <p>判据与手工检查共用 {@code DataL0Check}（同一份 Java 实现，不做脚本副本）。
     * 有违规时只 WARN 不中断：采集本身已完成，中断反而让人以为没采到。
     */
    static void guardL0(Container c) {
        try {
            var report = c.get(com.jujin.agent.storage.db.DataL0Check.class).check();
            if (report.ok()) {
                LOG.info("[l0] {}", report.summary());
            } else {
                LOG.warn("[l0] {} —— 请先修数据再跑回测/出结论", report.summary());
                report.violations().forEach((k, v) -> {
                    if (v > 0) LOG.warn("[l0]   {} = {}", k, v);
                });
            }
        } catch (RuntimeException e) {
            LOG.warn("[l0] 校验跳过: {}", e.getMessage());
        }
    }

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
            int n = c.get(com.jujin.agent.market.collect.MarginCollector.class).collectAllIfStale();
            LOG.info("[collect] margin rows: {}", n);
        });
        // ── 估值历史（日频 PE/PB）— 分位因子的数据前提，越早开始积越有历史 ──
        step("collect", "valuation", () -> {
            int n = c.get(com.jujin.agent.market.collect.ValuationCollector.class).collectAllIfStale();
            LOG.info("[collect] valuation rows: {}", n);
        });
        step("collect", "alerts check", () -> {
            var client = c.get(TencentQuoteClient.class);
            var triggered = c.get(AlertService.class).check(code -> {
                try {
                    var q = client.fetchOne(com.jujin.agent.storage.StockIdentity.of(
                        code, com.jujin.agent.storage.Market.detect(code)));
                    return q == null ? null : q.curPrice();
                } catch (java.io.IOException | InterruptedException e) {
                    // 取价失败按"本次跳过"处理 —— 告警是反复执行的，单次网络抖动不该让整轮失败
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    return null;
                }
            });
            for (var fired : triggered) {
                var a = fired.alert();
                // 通知带上账户：预警是"谁的关注"，推送也要回到它的主人
                c.get(EventBus.class).publish(new NotifyEvent.PriceAlert(
                    a.code(), a.name(), a.direction(), a.targetPrice(),
                    "预警[" + fired.accountId() + "]: " + a.name() + "(" + a.code() + ") "
                        + a.direction() + " " + a.targetPrice()));
                c.get(WebhookClient.class)
                    .send("价格预警[" + fired.accountId() + "]: " + a.name() + "(" + a.code() + ") "
                        + a.direction() + " " + a.targetPrice());
            }
        });
        // ── 增量预计算：L1 数据采集 → L2 预计算 ──
        // 15:30 K 线采集完成后，K 线文件已更新到最新交易日。
        // 此时调 sync() 对比 L1/L2 日期边界，有缺口则触发 precomputeIncremental。
        // 若 L2 为空（首次初始化），sync() 会跳过并提示需要先预计算（POST /api/precompute/factor）。
        // 此步完成后的 L2 数据供 17:00 batch 评分使用。
        step("collect", "precompute sync", () -> {
            var syncResult = c.get(com.jujin.agent.quant.precompute.FactorPrecomputeService.class).sync();
            if (syncResult.synced()) {
                LOG.info("[collect] precompute synced: {} → {}", syncResult.from(), syncResult.to());
            } else {
                LOG.debug("[collect] precompute sync skipped: {}", syncResult.message());
            }
        });
        // ── 决策账本回填（放在采集/预计算之后：它依赖已入库的日线做 T+N 计算）──
        // 为什么每天都跑：账本是**累积型**数据 —— 今天不回填，那天就永久缺样本。
        // 只填"已到期"的（按每条决策自己的 horizon），未到期的一条不动。
        step("collect", "ledger backfill", () -> {
            // **按账户分别回填**：账本是账户私有数据（各自的库），
            // 跨账户聚合会把"别人的准确率"算进你的统计。
            var backfill = c.get(com.jujin.agent.judgment.LedgerBackfill.class);
            for (var account : c.get(com.jujin.agent.account.AccountStore.class).list()) {
                var summary = backfill.run(account.accountId(), java.time.LocalDate.now());
                if (summary.filled() + summary.skippedNoData() > 0) {
                    LOG.info("[collect] ledger backfill({}): filled={} noData={} notMature={}",
                        account.accountId(), summary.filled(),
                        summary.skippedNoData(), summary.skippedNotMature());
                }
            }
        });
        // ── L0 守门（最后一步，覆盖上面所有写入）──
        step("collect", "l0 guard", () -> guardL0(c));
    }

    /** weekly-collect — 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）。 */
    public static void weeklyCollect(Container c) {
        step("weekly-collect", "K-line", () -> {
            int n = c.get(DataCollector.class).collectAll();
            LOG.info("[weekly-collect] full market recollect: {} bars", n);
            int d = c.get(DataCollector.class).collectDrifted();
            LOG.info("[weekly-collect] drifted recollect: {} bars", d);
        });
        step("weekly-collect", "l0 guard", () -> guardL0(c));
        // 一致预期按周补采（7 天 stale）— 盈利预测随研报发布调整，周级节奏；
        // 采集日序列连续后，"预期修正"类时序因子才有数据可用。
        step("weekly-collect", "consensus", () -> {
            int n = c.get(com.jujin.agent.market.collect.ConsensusCollector.class).collectStale(7);
            LOG.info("[weekly-collect] consensus collected: {} stocks", n);
        });
        step("weekly-collect", "precompute", () -> {
            c.get(com.jujin.agent.quant.precompute.FactorPrecomputeService.class)
                .precomputeAll(LocalDate.now().minusDays(120), LocalDate.now());
            LOG.info("[weekly-collect] precompute all done");
        });
    }

    /** batch — 全市场量化评分 + 荐股。 */
    public static void batch(Container c) {
        // 在跑的回测会吃掉 CPU —— 批量评分让路（判据来自唯一编排点，不是引擎的静态表）
        if (c.get(com.jujin.agent.quant.backtest.BacktestJobService.class).runningCount() > 0) {
            LOG.info("[batch] skipped — backtest in progress");
            return;
        }
        var bds = c.get(com.jujin.agent.quant.score.BatchScoringService.class);
        if (!bds.isRunning()) {
            var result = bds.run();
            LOG.info("[batch] scoring done: {} stocks", result.totalScored());
        }
    }

    /** reflect — 回顾待定记忆条目。 */
    public static void reflect(Container c) {
        try {
            c.get(com.jujin.agent.assess.engine.DiagnosisEngine.class).resolveAllPending();
            LOG.info("[reflect] resolved all pending entries");
        } catch (Exception e) {
            LOG.warn("[reflect] failed: {}", e.getMessage());
        }
    }

    /** cleanup — 过期检查点 / 批量输出 / 回测快照 / 节点缓存 / HTML 报告清理 + 库膨胀提示。 */
    public static void cleanup(Container c) {
        try {
            int purged = 0;
            var root = StoragePaths.home();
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
            // 事件/快照库的保留期清理（原来靠 JSONL 滚动归档，现在一条 DELETE）
            // 250 个自然日：新闻/公告/估值/两融/资金流/一致预期的历史边际价值递减，
            // 而它们每天全市场写入，不清理会线性膨胀。
            try {
                var store = c.get(com.jujin.agent.storage.db.PayloadStore.class);
                var cutoff = java.time.LocalDate.now().minusDays(EVENT_RETENTION_DAYS);
                int rows = 0;
                for (String table : new String[]{"news", "announcements",
                        "valuation", "margin", "fundflow", "consensus"}) {
                    rows += store.purgeBefore(table, cutoff);
                }
                if (rows > 0) LOG.info("[cleanup] 库保留期清理 {} 行（早于 {}）", rows, cutoff);
            } catch (RuntimeException e) {
                LOG.warn("[cleanup] 库保留期清理失败: {}", e.getMessage());
            }
            LOG.info("[cleanup] purged {} stale files", purged);
            dbBloatWarn(root);
        } catch (Exception e) {
            LOG.warn("[cleanup] failed: {}", e.getMessage());
        }
    }

    /**
     * 库膨胀提示 —— 换库 SQLite 后口径变化：
     * H2 的 MVStore 空洞需重启 {@code SHUTDOWN COMPACT}（DbCompactHook，已随 H2 一并移除）；
     * SQLite 的 {@code VACUUM} 可在线执行，删除行后文件不会自动缩小，因此只在超阈值时提示人工/定时 VACUUM。
     */
    private static void dbBloatWarn(java.nio.file.Path home) {
        final long thresholdMb = 2048;
        // 查**公开数据根**下的五个库：原来查的是 store/fundamentals.db 与 store/market.db ——
        // 那是旧布局的名字，五库分家后这两个文件根本不存在，检查永远不触发。
        for (var dbFile : StoragePaths.PUBLIC_DBS) {
            var f = StoragePaths.data().resolve(dbFile).toFile();
            if (f.exists() && f.length() > thresholdMb * 1048576L) {
                LOG.warn("[cleanup] {} 已膨胀至 {}MB(阈值 {}MB) — 建议执行 VACUUM 回收空间",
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
        TaskProgress.enter(task, name);
        try { r.run(); }
        catch (Exception e) {
            LOG.warn("[{}] {} failed: {}", task, name, e.getMessage());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            TaskProgress.done(task);
        }
    }
}
