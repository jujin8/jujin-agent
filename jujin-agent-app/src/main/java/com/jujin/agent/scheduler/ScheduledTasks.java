package com.jujin.agent.scheduler;

import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.account.AlertService;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.client.WebhookClient;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.event.EventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
        var market = c.get(com.jujin.agent.market.collect.MarketCollectionTasks.class);
        step("collect", "index", () -> LOG.info("[collect] market indexes: {}", market.indexes()));
        step("collect", "K-line", () -> LOG.info("[collect] full market stale: {} bars", market.staleKlines()));
        // 复权基准失效检测：前复权数据除权后整体过期，定向重采失效股
        step("collect", "drifted recollect",
            () -> LOG.info("[collect] drifted recollect: {} bars", market.driftedRecollect()));
        step("collect", "sector",
            () -> LOG.info("[collect] sector entries: {}", market.sectors()));
        // ── 融资融券（日频，盘后更新）— 北向停披后资金面少数仍有信息量的维度 ──
        // 增量采集：上游一次返回近 60 日，本地已有最新日期的股票只补新行。
        step("collect", "margin", () -> LOG.info("[collect] margin rows: {}", market.margin()));
        // ── 估值历史（日频 PE/PB）— 分位因子的数据前提，越早开始积越有历史 ──
        step("collect", "valuation",
            () -> LOG.info("[collect] valuation rows: {}", market.valuation()));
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
        // 增量预计算：K 线采完后对齐 L1/L2 日期边界（口径在量化域，见 PrecomputeTasks）
        step("collect", "precompute sync", () -> {
            LOG.info("[collect] precompute {}", c.get(com.jujin.agent.quant.precompute.PrecomputeTasks.class).sync());
        });
        // ── 决策账本回填（放在采集/预计算之后：它依赖已入库的日线做 T+N 计算）──
        // 为什么每天都跑：账本是**累积型**数据 —— 今天不回填，那天就永久缺样本。
        // 只填"已到期"的（按每条决策自己的 horizon），未到期的一条不动。
        step("collect", "ledger backfill", () -> {
            // **按账户分别回填**：账本是账户私有数据（各自的库），
            // 跨账户聚合会把"别人的准确率"算进你的统计。
            var backfill = c.get(com.jujin.agent.judgment.LedgerBackfill.class);
            for (var account : c.get(com.jujin.agent.account.AccountDirectoryPort.class).list()) {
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
        var market = c.get(com.jujin.agent.market.collect.MarketCollectionTasks.class);
        step("weekly-collect", "K-line", () -> {
            LOG.info("[weekly-collect] full market recollect: {} bars", market.fullRecollect());
            LOG.info("[weekly-collect] drifted recollect: {} bars", market.driftedRecollect());
        });
        step("weekly-collect", "l0 guard", () -> guardL0(c));
        // 一致预期按周补采（7 天 stale）— 盈利预测随研报发布调整，周级节奏；
        // 采集日序列连续后，"预期修正"类时序因子才有数据可用。
        step("weekly-collect", "consensus",
            () -> LOG.info("[weekly-collect] consensus collected: {} stocks", market.consensusStale(7)));
        step("weekly-collect", "precompute", () -> {
            c.get(com.jujin.agent.quant.precompute.PrecomputeTasks.class).all(120);
            LOG.info("[weekly-collect] precompute all done");
        });
    }

    /** batch — 全市场量化评分 + 荐股（"回测在跑就让路"这条纪律在域里，见 BatchScoringTask）。 */
    public static void batch(Container c) {
        LOG.info("[batch] {}", c.get(com.jujin.agent.quant.score.BatchScoringTask.class).run());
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

    /** content-audit — 账户内容索引与对象正文的一致性检查；有 issue 才告警。 */
    public static void auditContentIndex(Container c) {
        step("content-audit", "accounts", () -> {
            var accountIds = c.get(com.jujin.agent.account.AccountDirectoryPort.class).list()
                .stream().map(a -> a.accountId()).toList();
            boolean repairSafe = Boolean.parseBoolean(c.get(
                com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve("agent.scheduler.content-audit.repair", "true"));
            if (repairSafe) {
                var repair = c.get(com.jujin.agent.content.docs.IndexRepair.class);
                for (String accountId : accountIds) {
                    try {
                        var result = repair.repair(accountId, true, false);
                        if (result.changed()) {
                            LOG.info("[content-audit] {} 安全修复 {} 条", accountId,
                                result.actions().size());
                        }
                    } catch (RuntimeException e) {
                        LOG.warn("[content-audit] {} 修复失败: {}", accountId, e.getMessage());
                    }
                }
            }
            var summary = c.get(com.jujin.agent.content.docs.ContentIndexAuditor.class)
                .auditAll(accountIds);
            if (summary.clean()) {
                LOG.info("[content-audit] {} 个账户，文档/报告索引一致", summary.accounts());
                return;
            }

            String top = summary.audits().stream()
                .filter(a -> !a.clean())
                .limit(5)
                .map(a -> a.accountId() + "(" + a.issues().size() + ")")
                .toList().toString();
            for (var audit : summary.audits()) {
                if (audit.clean()) continue;
                LOG.warn("[content-audit] {} 索引问题 {} 条: {}", audit.accountId(),
                    audit.issues().size(), audit.issues().stream().limit(3).toList());
            }
            String msg = "内容索引一致性告警：账户 " + summary.issueAccounts() + "/"
                + summary.accounts() + "，问题 " + summary.issueCount() + " 条"
                + "（" + top + "）；请检查账户库 document_index/report_index 与对象正文。";
            LOG.warn("[content-audit] {}", msg);
            c.get(EventBus.class).publish(new NotifyEvent.ContentIndexAlert(
                summary.issueAccounts(), summary.issueCount(), msg));
            c.get(WebhookClient.class).send(msg);
        });
    }

    /** cleanup — 过期文件与库表清理（口径在存储域，见 RetentionSweep）。 */
    public static void cleanup(Container c) {
        var s = c.get(com.jujin.agent.storage.maintenance.RetentionSweep.class).run();
        LOG.info("[cleanup] purged {} files, {} rows", s.purgedFiles(), s.purgedRows());
        if (!s.bloated().isEmpty()) {
            LOG.warn("[cleanup] 库已膨胀，建议执行 VACUUM 回收空间: {}", s.bloated());
        }
        // 命令审计按保留期清理；与内容索引清理一样，失败不影响其它清理步骤。
        step("cleanup", "command audit", () -> {
            String raw = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve("agent.command.audit.retention-days", "90");
            int days;
            try { days = Integer.parseInt(raw == null ? "90" : raw.strip()); }
            catch (NumberFormatException e) { days = 90; }
            if (days <= 0) {
                LOG.info("[cleanup] command audit retention disabled ({}d)", days);
                return;
            }
            var cutoff = java.time.Instant.now().minus(java.time.Duration.ofDays(days));
            var audit = c.get(com.jujin.agent.command.CommandAuditStore.class);
            long deleted = 0;
            for (var account : c.get(com.jujin.agent.account.AccountDirectoryPort.class).list()) {
                deleted += audit.purgeOlderThan(account.accountId(), cutoff);
            }
            if (deleted > 0) {
                LOG.info("[cleanup] command audit purged {} rows older than {}d", deleted, days);
            }
        });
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
