package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.strategy.MomentumPlugin;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.local.storage.db.FileJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回测编排的唯一来源 —— 阈值默认值与拒绝语义。
 *
 * <p>为什么必须钉住：C2 之前，同样的回测在两条入口上用的是**两份默认值**
 * （Ability 里硬编码 75/60/45，HTTP 侧另写一遍）。阈值直接决定"哪一天算强/算弱"，
 * 两套来源 = agent 跑的结果和用户手点的结果不可比，而这种不可比**不会报错**。
 *
 * <p>这里只测"提交期的判定"，不真的跑回测（跑起来要读 16G 因子库）：
 * 引擎/信号源传 null 即可——参数校验排在就绪检查之前，正是为了能这么测。
 */
class BacktestJobServiceTest {

    private static final List<StrategyPlugin> PLUGINS = List.of(new MomentumPlugin());

    private static BacktestJobService service() {
        return new BacktestJobService(PLUGINS, null, null, null, null);
    }

    private static BacktestJobService.Request req(String strategy, String from, String to) {
        return BacktestJobService.Request.basic(strategy, LocalDate.parse(from), LocalDate.parse(to), 100_000d);
    }

    // ── 默认值只有一份 ──────────────────────────────────────

    /** 不传阈值 → 用服务里的常量；这两个值就是两条入口共同的口径。 */
    @Test
    void timingDefaultsComeFromTheService() {
        var r = req("momentum", "2024-01-02", "2024-03-01");

        assertEquals(75d, r.full(), "满仓阈值默认值");
        assertEquals(60d, r.half(), "半仓阈值默认值");
        assertEquals(45d, r.caution(), "谨慎阈值默认值");
        assertEquals(BacktestJobService.DEFAULT_CAPITAL, r.capital());
    }

    /** 传了就用传的（命令行标定用）。 */
    @Test
    void requestPayloadRoundTripsThroughDurableQueueCodec() {
        var req = new BacktestJobService.Request("momentum",
            LocalDate.parse("2024-01-02"), LocalDate.parse("2024-03-01"),
            123_456d, 80d, 65d, 50d, Map.of("x", 1.5), 3);
        var payload = BacktestJobService.encodeRequest(req);
        var decoded = BacktestJobService.decodeRequest(payload);
        assertEquals(req, decoded);
    }

    @Test
    void explicitTimingOverridesDefaults() {
        var r = new BacktestJobService.Request("momentum",
            LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 1), 200_000d,
            80d, 65d, 50d, Map.of(), null);

        assertEquals(80d, r.full());
        assertEquals(65d, r.half());
        assertEquals(50d, r.caution());
    }

    /** 只有仍在 RUNNING 的 run 能接受取消；未知/终态明确拒绝。 */
    @Test
    void cancelOnlyAcceptsRunningRun() {
        var svc = service();
        var from = LocalDate.of(2024, 1, 2);
        var to = LocalDate.of(2024, 3, 1);
        svc.track(new BacktestJobService.Run("bt-running", BacktestJobService.State.RUNNING,
            "momentum", from, to, 10, null, 0, 1, 20, "2024-01-03"));
        assertTrue(svc.cancel("bt-running"));
        assertFalse(svc.cancel("missing"));
        svc.track(new BacktestJobService.Run("bt-done", BacktestJobService.State.DONE,
            "momentum", from, to, 100, "完成", 0, 1, 20, "2024-03-01"));
        assertFalse(svc.cancel("bt-done"));
    }

    // ── 拒绝语义（带状态码，两条入口各自表达） ──────────────

    private static int statusOf(BacktestJobService.Submit s) {
        return assertInstanceOf(BacktestJobService.Rejected.class, s).status();
    }

    @Test
    void unknownStrategyIs400() {
        var s = service().submit(req("no-such-strategy", "2024-01-02", "2024-03-01"), null);
        assertEquals(400, statusOf(s));
        assertTrue(((BacktestJobService.Rejected) s).message().contains("momentum"),
            "拒绝信息要带可选策略，调用方才能自助纠正");
    }

    @Test
    void blankStrategyIs400() {
        assertEquals(400, statusOf(service().submit(req("  ", "2024-01-02", "2024-03-01"), null)));
        assertEquals(400, statusOf(service().submit(null, null)));
    }

    @Test
    void reversedRangeIs400() {
        assertEquals(400, statusOf(service().submit(req("momentum", "2024-03-01", "2024-01-02"), null)),
            "截止日必须晚于起始日 —— 相等也不算");
    }

    @Test
    void tooLongRangeIs400() {
        var from = LocalDate.of(2024, 1, 1);
        var tooFar = from.plusYears(BacktestJobService.MAX_YEARS + 1);
        var r = BacktestJobService.Request.basic("momentum", from, tooFar, 100_000d);

        assertEquals(400, statusOf(service().submit(r, null)));
    }

    /** topN 不再静默忽略：0/负数直接 400，而不是"传了也白传"。 */
    @Test
    void nonPositiveMaxHoldingsIs400() {
        var from = LocalDate.of(2024, 1, 2);
        var to = LocalDate.of(2024, 3, 1);
        assertEquals(400, statusOf(service().submit(
            new BacktestJobService.Request("momentum", from, to, 100_000d,
                null, null, null, Map.of(), 0), null)));
        assertEquals(400, statusOf(service().submit(
            new BacktestJobService.Request("momentum", from, to, 100_000d,
                null, null, null, Map.of(), -3), null)));
    }

    /**
     * 合法的持仓上限必须被带进请求（此前 handler 解析后直接丢弃）。
     *
     * <p>值取 3 而不是 7：择时 {@code targetCount} 最多 5，传 7 在行为上什么都验证不到
     * —— 那正是这次要修的"传了看不出区别"。
     */
    @Test
    void maxHoldingsIsCarriedOnTheRequest() {
        var r = new BacktestJobService.Request("momentum",
            LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 1), 100_000d,
            null, null, null, Map.of(), 3);

        assertEquals(3, r.maxHoldings());
        assertNull(BacktestJobService.Request.basic("momentum", LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 1), 100_000d).maxHoldings(), "旧签名不带上限 = 用策略默认");
    }

    @Test
    void nonPositiveCapitalIs400() {
        var r = new BacktestJobService.Request("momentum",
            LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 1), 0d, null, null, null, Map.of(), null);

        assertEquals(400, statusOf(service().submit(r, null)));
    }

    /** 参数都没问题、但引擎没注入 → 503（部署问题，不是调用方的错）。 */
    @Test
    void missingEngineIs503() {
        assertEquals(503, statusOf(service().submit(req("momentum", "2024-01-02", "2024-03-01"), null)),
            "参数校验要排在就绪检查之前 —— 否则参数错会被部署问题盖住");
    }

    /** canonical id 能过策略解析，才会走到引擎就绪检查。 */
    @Test
    void canonicalStrategyResolvesBeforeRejection() {
        assertEquals(503,
            statusOf(service().submit(req("momentum", "2024-01-02", "2024-03-01"), null)),
            "策略解析通过后才会走到引擎就绪检查");
    }

    /** 历史别名已退场：trend 不再映射 momentum，必须在提交期 400。 */
    @Test
    void historicalStrategyAliasIsRejected() {
        var rejected = assertInstanceOf(BacktestJobService.Rejected.class,
            service().submit(req("trend", "2024-01-02", "2024-03-01"), null));
        assertEquals(400, rejected.status());
        assertTrue(rejected.message().contains("未知策略"), rejected.message());
        assertTrue(rejected.message().contains("momentum"), rejected.message());
    }

    /**
     * 并发闸：许可占满时必须是 **429**，而不是排队或静默开始。
     *
     * <p>用 maxConcurrent=0 让 tryAcquire 恒失败 —— 否则要真跑两个回测才能占满，
     * 测试就依赖引擎与数据了。工程实例（engine/factories）用空参构造，
     * 只为通过"就绪检查"，不会被真正执行。
     */
    @Test
    void concurrencyGateReturns429() {
        var svc = new BacktestJobService(PLUGINS,
            new com.jujin.agent.quant.backtest.BacktestEngine(),
            new ScoringSignalProviderFactory(null, null, null, null, null, null, null, 7),
            new KlineMarketDataAccessFactory(null, null), null, 0);

        var s = svc.submit(req("momentum", "2024-01-02", "2024-03-01"), null);

        assertEquals(429, statusOf(s), "占满后应是 429，调用方据此退避重试");
        assertTrue(((BacktestJobService.Rejected) s).message().contains("并发"),
            "拒绝信息要说明是并发受限: " + ((BacktestJobService.Rejected) s).message());
    }

    @Test
    void strategyIdsAreExposedForErrorMessages() {
        assertEquals(List.of("momentum"), service().strategyIds());
    }

    // ── 跨副本：状态与取消都以共享 job 为准 ──────────────────

    /** 本副本没有这个 runId 时，进度要从共享 job 读出来（提交在 A、查询在 B）。 */
    @Test
    void statusFallsBackToSharedJob(@TempDir Path home) {
        var shared = new FileJobStore(home);
        shared.save(job("bt-remote", JobStore.RUNNING, 25, 10));
        var svc = new BacktestJobService(PLUGINS, null, null, null, null, shared);

        var run = svc.status("bt-remote");
        assertNotNull(run, "B 必须能查到 A 提交的回测");
        assertEquals(BacktestJobService.State.RUNNING, run.state());
        assertEquals("momentum", run.strategyId());
        assertEquals(25, run.percent());

        assertTrue(svc.cancel("bt-remote"), "B 的取消必须落到共享状态");
        assertEquals(BacktestJobService.State.CANCELLED, svc.status("bt-remote").state());
    }

    /** 本副本仍在跑、但共享状态已被别的副本取消 —— 状态面必须立刻显示取消，而不是等下一个交易日。 */
    @Test
    void localRunningRunReportsSharedCancellation(@TempDir Path home) {
        var shared = new FileJobStore(home);
        shared.save(job("bt-local", JobStore.RUNNING, 40, 16));
        var svc = new BacktestJobService(PLUGINS, null, null, null, null, shared);
        svc.track(new BacktestJobService.Run("bt-local", BacktestJobService.State.RUNNING,
            "momentum", LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 1),
            40, null, 0, 16, 40, "2024-02-01"));

        assertTrue(shared.cancel("bt-local", "B 副本取消"));

        assertEquals(BacktestJobService.State.CANCELLED, svc.status("bt-local").state(),
            "本地 RUNNING 不能盖住共享的终态");
    }

    private static JobStore.Job job(String id, String state, int percent, int currentDay) {
        return new JobStore.Job(id, "backtest", state, percent, null,
            Map.of("strategyId", "momentum",
                "from", "2024-01-02", "to", "2024-03-01",
                "currentDay", currentDay, "totalDays", 40,
                "lastDate", "2024-02-01"), 0, 0);
    }

    /**
     * 进度分母必须与引擎的推进口径同源（交易日，不是日历天）。
     *
     * <p>实测缺陷：2022-10-01 → 2026-10-31 跑完后进度显示 "985/1491"，
     * 看起来像没跑完 —— 引擎只推进 985 个交易日，分母却用了 1491 个日历天。
     * 985 这个数字同时是那次运行 metrics.totalPeriods 的值，等于顺手交叉验证了同源。
     */
    @Test
    void totalDaysCountsTradingDaysNotCalendarDays() {
        assertEquals(985, BacktestJobService.tradingDaysBetween(
            LocalDate.parse("2022-10-01"), LocalDate.parse("2026-10-31")),
            "与 BacktestEngine 的交易日推进口径一致");
    }

    /** 整段都是休市日时仍返回 1（分母不能是 0，否则进度百分比会除零）。 */
    @Test
    void totalDaysIsAtLeastOneOnNonTradingRange() {
        assertEquals(1, BacktestJobService.tradingDaysBetween(
            LocalDate.parse("2024-01-06"), LocalDate.parse("2024-01-07")),
            "周六→周日：0 个交易日，但分母不能为 0");
    }
}
