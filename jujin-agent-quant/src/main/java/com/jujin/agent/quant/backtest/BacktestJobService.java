package com.jujin.agent.quant.backtest;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.contract.StrategyPlugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.runtime.job.JobStore;

/**
 * 回测任务的**唯一编排点** —— 提交、校验、并发闸、进度、持久化都在这里。
 *
 * <h2>为什么要它</h2>
 * 在它之前，同一个动作有三套编排：{@code BacktestAbility}（agent 触发）、
 * {@code POST /api/backtest/run}（Web/CLI 触发）、CLI 轮询。三套各自组装
 * engine / 信号源 / 择时门 / 组合管理器，结果：
 * <ul>
 *   <li><b>阈值默认值分叉</b>：Ability 里硬编码 75/60/45，HTTP 侧从请求参数取
 *       （默认值也是 75/60/45，但**是两个来源**）—— agent 跑的回测与用户手点跑的
 *       回测可能不是同一个口径，而这直接决定结果可比性；</li>
 *   <li><b>结果可达性不同</b>：HTTP 路径会 {@code serializer.persist}，
 *       Ability 路径只留在内存里 —— 同样一个 runId，一条路能按 id 查历史，另一条不能；</li>
 *   <li><b>保护不一致</b>：并发闸与参数校验只有 HTTP 侧有。</li>
 * </ul>
 *
 * <h2>刻意不放在这里的东西</h2>
 * <b>策略健康自检与回退</b>留在调用方（{@code StrategyHealthService} 在 app 模块）。
 * 那是"要不要跑这个策略"的**调用策略**，不是"怎么跑一次回测"的编排；
 * 塞进来会让 quant 反向依赖 app。
 */
public final class BacktestJobService {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestJobService.class);

    /** 初始资金默认值 —— **唯一来源**（此前 Ability 与 HTTP 各写各的 100000 / 1000000）。 */
    public static final double DEFAULT_CAPITAL = 100_000d;

    /** 择时门控默认阈值 —— **唯一来源**。满仓 / 半仓 / 谨慎。 */
    public static final double DEFAULT_TIMING_FULL = 75d;
    public static final double DEFAULT_TIMING_HALF = 60d;
    public static final double DEFAULT_TIMING_CAUTION = 45d;

    /** 单次回测的区间上限（年）。超过就拆批 —— 一年约 20 分钟，再长没有实用价值。 */
    public static final int MAX_YEARS = 10;

    /** 并发回测上限。回测吃满 CPU，放开只会让每个都变慢。 */
    public static final int MAX_CONCURRENT = 2;

    public enum State { RUNNING, DONE, FAILED, CANCELLED }

    /** 一次回测的可见状态（进度查询与结果取用都读它）。 */
    public record Run(String runId, State state, String strategyId, LocalDate from, LocalDate to,
                      int percent, String summary, long elapsedMs,
                      int currentDay, int totalDays, String lastDate) {}

    /**
     * 一次回测请求。
     *
     * @param timingFull/half/caution 择时阈值，{@code null} = 用服务里的默认值
     * @param formOverrides 策略参数覆盖（保留给后续可调策略），可为空
     * @param maxHoldings 最多持有几只（{@code null} = 用策略默认）。
     *        HTTP 上叫 {@code ?topN=}（历史名，与 {@code TradeParams.topN}/{@code /api/batch/scores?topN}
     *        不是一回事），内部一律用这个名字 —— 同一个 {@code topN} 指三样东西，读代码必乱。
     */
    public record Request(String strategyId, LocalDate from, LocalDate to, double capital,
                          Double timingFull, Double timingHalf, Double timingCaution,
                          Map<String, Double> formOverrides, Integer maxHoldings) {

        /**
         * 基本盘请求：只给策略与区间，其余全用服务默认。
         *
         * <p>用它替代原来的 8 参兼容构造器 —— `null, null, null, Map.of()` 这种靠数位置的
         * 调用没人看得懂，而且加一个组件就全走样。
         */
        public static Request basic(String strategyId, LocalDate from, LocalDate to,
                                    double capital) {
            return new Request(strategyId, from, to, capital, null, null, null, Map.of(), null);
        }

        double full() { return timingFull == null ? DEFAULT_TIMING_FULL : timingFull; }
        double half() { return timingHalf == null ? DEFAULT_TIMING_HALF : timingHalf; }
        double caution() { return timingCaution == null ? DEFAULT_TIMING_CAUTION : timingCaution; }
        Map<String, Double> overrides() { return formOverrides == null ? Map.of() : formOverrides; }
    }

    /** 进度与终态回调。会话事件流、EventBus、日志各写各的实现，服务不关心。 */
    public interface Listener {
        default void progress(String runId, LocalDate day, int done, int total) { }
        default void done(String runId, BacktestResult result, long elapsedMs, int days) { }

        /**
         * 回测开始（引擎 sink 的第一个事件）。
         *
         * <p>这三条回调此前**从未被调用过**：{@code run} 走的是 5 参重载，sink 是
         * {@code BacktestEventSink.noop()}。于是 app 侧的 {@code backtest.events} 订阅
         * 只有 {@code Progress} 真正收到过事件 —— 完不成、也不会有成交事件。
         * 2026-11-10 接上 sink 时发现。
         */
        default void started(String runId, String strategyId, int totalDays,
                             LocalDate start, LocalDate end) { }

        /** 当日有成交（决策账本、成交流水靠它）。 */
        default void ordersExecuted(String runId, LocalDate date, java.util.List<Order> orders,
                                    java.util.Map<String, PortfolioManager.ExitFill> exitFills,
                                    double nav) {
            ordersExecuted(runId, date, orders, exitFills, nav, java.util.Map.of());
        }

        /**
         * 带选股分数的版本（决策账本要拿它当"置信度"）。
         *
         * <p>回测里唯一可用的"有多确信"就是这个策略分数 —— 它和 PM 的自评不是一回事，
         * 所以账本按 {@code source} 分开存。
         */
        default void ordersExecuted(String runId, LocalDate date, java.util.List<Order> orders,
                                    java.util.Map<String, PortfolioManager.ExitFill> exitFills,
                                    double nav, java.util.Map<String, Double> scores) { }

        /** 引擎内部完成（早于 {@link #done} —— done 还包含持久化）。 */
        default void completed(String runId, BacktestResult result) { }
        default void failed(String runId, String error) { }
    }

    /** 提交结果：要么拿到 runId，要么拿到**带状态码的拒绝**（两种界面各自表达）。 */
    public sealed interface Submit permits Accepted, Rejected { }
    public record Accepted(String runId, String strategyId, int totalDays) implements Submit { }
    public record Rejected(int status, String message) implements Submit { }

    private final List<StrategyPlugin> plugins;
    private final BacktestEngine engine;
    private final ScoringSignalProviderFactory signals;
    private final KlineMarketDataAccessFactory market;
    private final BacktestSerializer serializer;
    private final Semaphore slots;
    /** 实际生效的并发上限（测试可用 0 构造）—— 拒绝文案读它，别读常量。 */
    private final int maxConcurrent;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final JobStore jobs;
    /** 已请求取消、但还没在下一个交易日边界停下的 run。 */
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private final AtomicInteger seq = new AtomicInteger();

    // 显式 @Inject 只标在带 JobStore 的构造器上：容器要求本类**恰好一个** @Inject，
    // 其余构造器（含这个无 JobStore 的 5 参版本与测试用的并发上限口子）都只走显式调用。
    public BacktestJobService(List<StrategyPlugin> plugins, BacktestEngine engine,
                              ScoringSignalProviderFactory signals,
                              KlineMarketDataAccessFactory market,
                              BacktestSerializer serializer) {
        this(plugins, engine, signals, market, serializer, null, MAX_CONCURRENT);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public BacktestJobService(List<StrategyPlugin> plugins, BacktestEngine engine,
                              ScoringSignalProviderFactory signals,
                              KlineMarketDataAccessFactory market,
                              BacktestSerializer serializer, JobStore jobs) {
        this(plugins, engine, signals, market, serializer, jobs, MAX_CONCURRENT);
    }

    /**
     * 可指定并发上限 —— **仅供测试**覆盖"占满后返回 429"这条拒绝语义。
     *
     * <p>为什么需要这个口子：429 只有在许可被占满时才可能发生，而正常构造
     * 至少要真跑两个回测才能占满；那会让测试依赖真实引擎与数据。
     * 传 0 即可让 tryAcquire 恒失败，从而确定性地验证判定与状态码。
     */
    BacktestJobService(List<StrategyPlugin> plugins, BacktestEngine engine,
                       ScoringSignalProviderFactory signals,
                       KlineMarketDataAccessFactory market,
                       BacktestSerializer serializer, int maxConcurrent) {
        this(plugins, engine, signals, market, serializer, null, maxConcurrent);
    }

    BacktestJobService(List<StrategyPlugin> plugins, BacktestEngine engine,
                       ScoringSignalProviderFactory signals,
                       KlineMarketDataAccessFactory market,
                       BacktestSerializer serializer, JobStore jobs, int maxConcurrent) {
        this.plugins = plugins == null ? List.of() : List.copyOf(plugins);
        this.engine = engine;
        this.signals = signals;
        this.market = market;
        this.serializer = serializer;
        this.jobs = jobs;
        this.slots = new Semaphore(Math.max(0, maxConcurrent));
        this.maxConcurrent = Math.max(0, maxConcurrent);
    }

    /** 已注册的策略 id（两个入口都用它报"可选值"）。 */
    public List<String> strategyIds() {
        return plugins.stream().map(StrategyPlugin::id).toList();
    }

    /**
     * 提交一次回测。**立即返回** —— 长任务在虚拟线程里跑，进度走 {@link Listener}。
     */
    public Submit submit(Request req, Listener listener) {
        if (req == null || req.strategyId() == null || req.strategyId().isBlank()) {
            return new Rejected(400, "缺少 strategy");
        }
        var plugin = plugins.stream()
            .filter(p -> p.id().equals(StrategyPlugin.canonicalId(req.strategyId())))
            .findFirst().orElse(null);
        if (plugin == null) {
            return new Rejected(400, "未知策略: " + req.strategyId()
                + "（可选: " + String.join(", ", strategyIds()) + "）");
        }
        if (req.from() == null || req.to() == null) {
            return new Rejected(400, "缺少 from / to（YYYY-MM-DD）");
        }
        if (!req.to().isAfter(req.from())) {
            return new Rejected(400, "截止日必须晚于起始日");
        }
        if (req.from().plusYears(MAX_YEARS).isBefore(req.to())) {
            return new Rejected(400, "区间过长（上限 " + MAX_YEARS + " 年）—— 请缩短或分批");
        }
        if (!Double.isFinite(req.capital()) || req.capital() <= 0) {
            return new Rejected(400, "初始资金必须为正数");
        }
        // 不再静默忽略：非法值直接 400，而不是"传了也白传"
        if (req.maxHoldings() != null && req.maxHoldings() <= 0) {
            return new Rejected(400, "topN 必须为正数（含义：最多持有几只）");
        }
        if (engine == null || signals == null || market == null) {
            return new Rejected(503, "回测引擎未就绪（部署问题）：BacktestEngine / 信号工厂未注入");
        }
        if (!slots.tryAcquire()) {
            return new Rejected(429, "回测并发已达上限（" + maxConcurrent + " 个），请稍后再试");
        }

        String runId = "bt" + Long.toString(System.currentTimeMillis(), 36)
            + Integer.toString(seq.incrementAndGet() % 1000);
        // 进度分母必须是**交易日**：引擎按 TradingCalendar 跳过周末/休市日推进，
        // 用日历天会让进度永远停在 ~66%（实测 2022-10→2026-10：1491 日历天 vs 985 交易日，
        // 跑完仍显示 985/1491，看起来像没跑完）。
        int totalDays = tradingDaysBetween(req.from(), req.to());
        track(new Run(runId, State.RUNNING, plugin.id(), req.from(), req.to(),
            0, null, 0, 0, totalDays, ""));
        persist(runs.get(runId), null);

        // 组装只做一次 —— 两个入口共用同一份口径
        var config = new BacktestConfig(req.from(), req.to(), req.capital(),
            BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE, plugin.benchmarkCode(),
            BacktestConfig.DEFAULT_MIN_COMMISSION, BacktestConfig.DEFAULT_TRANSFER_FEE,
            req.overrides());
        // 本轮**唯一**一份交易参数：策略实例、组合构建、仓位上限都从它取。
        // 以前组合层另取一份 defaults，覆盖只对其中一半生效 —— 那种"改了没反应"最难查。
        var params = StrategyParams.defaultsFor(plugin.id());
        var trade = params.trade();
        if (req.maxHoldings() != null) trade = trade.withHoldingCap(req.maxHoldings());
        if (req.maxHoldings() != null) {
            // 说清"传了到底生没生效"：真正持有几只 = min(holdCount, 择时 targetCount≤5)，
            // 所以 momentum 传 6/7 这类值本来就不会有任何区别，别让调用方去猜。
            LOG.info("回测 {} 持仓上限 topN={} → holdCount={}（最终持仓还受择时 targetCount 约束，"
                + "动量/价值策略最多 5 只）", runId, req.maxHoldings(), trade.holdCount());
        }
        var base = signals.create(plugin, req.overrides(), trade);
        var provider = TimingGate.exemptStrategy(plugin.id())
            ? base
            : base.withTimingGate(new TimingGate(req.full(), req.half(), req.caution()));
        // 逆向逻辑（现金缓冲按回撤加仓）由**择时模式**表达，别再按策略 id 认字符串：
        // 新增同族策略时，字符串判断一定会漏。
        var portfolio = new PortfolioManagerImpl(req.capital(),
            trade.singleMaxPct() / 100.0, trade.cashBufferPct() / 100.0,
            params.timing().mode() == StrategyParams.TimingMode.CONTRARIAN);

        Thread.ofVirtual().name("backtest-" + runId).start(() ->
            // **作业作用域开在 worker 线程里**（ScopedValue 不跨线程，开在提交方等于没开）。
            // 作用域只为一件事存在：把"成功后才该发生"的副作用（通知）推迟到
            // 资源回收之后，并让它失败时不污染已提交的结果。
            com.jujin.freeway.commons.scoped.Defer.within(() -> {
            long t0 = System.currentTimeMillis();
            // 每次回测一份独立日志，文件名带 runId —— 长跑（一年约 20 分钟）出问题时
            // 能按 runId 直接定位那一次，而不是在滚动日志里按时间猜。
            var btLogger = java.util.logging.Logger.getLogger("com.jujin.agent.quant.backtest");
            com.jujin.freeway.commons.logging.JULFileHandler btHandler = null;
            try {
                var logPath = com.jujin.agent.storage.StoragePaths.home()
                    .resolve("logs").resolve("backtest-" + plugin.id() + "-" + runId + ".log");
                java.nio.file.Files.createDirectories(logPath.getParent());
                btHandler = new com.jujin.freeway.commons.logging.JULFileHandler(
                    logPath.toString(), 104_857_600L, 30, true, 250L);
                btHandler.setLevel(java.util.logging.Level.ALL);
                // **必须按线程名过滤**：JUL 的 handler 挂在共享 logger 上，
                // 不过滤的话并发回测的日志会互相串（实测：两个并发的 run 各写一份
                // 10KB 文件，而每份里都同时出现两个 runId 的记录）。
                btHandler.setFilter(r -> Thread.currentThread().getName()
                    .equals("backtest-" + runId));
                btLogger.addHandler(btHandler);

                var md = market.create();
                md.preloadRange(req.from(), req.to());
                var dayCounter = new AtomicInteger();
                var result = engine.run(config, provider, md, portfolio, day -> {
                    if (cancelled.contains(runId)
                            || (jobs != null && jobs.isCancelled(runId))) {
                        throw new java.util.concurrent.CancellationException("回测已取消");
                    }
                    int done = dayCounter.incrementAndGet();
                    int pct = (int) Math.min(99, done * 100L / totalDays);
                    var cur = runs.get(runId);
                    if (cur != null) {
                        var updated = new Run(cur.runId(), State.RUNNING, cur.strategyId(),
                            cur.from(), cur.to(), pct, null, 0,
                            done, totalDays, day.toString());
                        runs.put(runId, updated);
                        persist(updated, null);
                    }
                    listener.progress(runId, day, done, totalDays);
                }, new BacktestEventSink() {
                    // **真正的 sink**：此前传的是 noop，Started/OrderExecuted/Completed 全丢
                    @Override public void onStarted(String strategyId, int totalDays,
                                                    LocalDate start, LocalDate end) {
                        try { listener.started(runId, strategyId, totalDays, start, end); }
                        catch (RuntimeException ignored) { /* 事件消费者故障不影响回测 */ }
                    }

                    @Override public void onOrderExecuted(LocalDate date, java.util.List<Order> executed,
                                                          java.util.Map<String,
                                                              PortfolioManager.ExitFill> exitFills,
                                                          double nav,
                                                          java.util.Map<String, Double> scores) {
                        try { listener.ordersExecuted(runId, date, executed, exitFills, nav, scores); }
                        catch (RuntimeException ignored) { }
                    }

                    @Override public void onCompleted(BacktestResult r) {
                        try { listener.completed(runId, r); }
                        catch (RuntimeException ignored) { }
                    }
                });
                long elapsed = System.currentTimeMillis() - t0;
                // **两条入口都持久化**：同一个 runId 在哪条路上跑，都能按 id 回查
                if (serializer != null) {
                    try {
                        serializer.persist(result, runId, base.diagnostics());
                    } catch (RuntimeException e) {
                        LOG.warn("回测结果持久化失败 runId={}: {}", runId, e.getMessage());
                    }
                }
                finishRun(runId, result, elapsed, dayCounter.get(), listener);
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - t0;
                boolean wasCancelled = e instanceof java.util.concurrent.CancellationException
                    || cancelled.contains(runId);
                String why = wasCancelled ? "已取消"
                    : (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                var cur = runs.get(runId);
                if (cur != null) {
                    var failed = new Run(cur.runId(),
                        wasCancelled ? State.CANCELLED : State.FAILED, cur.strategyId(),
                        cur.from(), cur.to(), 0, why, elapsed,
                        cur.currentDay(), cur.totalDays(), cur.lastDate());
                    runs.put(runId, failed);
                    persist(failed, why);
                }
                if (wasCancelled) {
                    LOG.info("Backtest cancelled runId={}", runId);
                } else {
                    LOG.error("Backtest failed runId={}: {}", runId, why);
                }
                listener.failed(runId, why);
            } finally {
                cancelled.remove(runId);
                if (btHandler != null) {
                    btLogger.removeHandler(btHandler);
                    btHandler.close();
                }
                slots.release();
            }
            }));

        return new Accepted(runId, plugin.id(), totalDays);
    }

    /**
     * 区间内的**交易日**数 —— 与 {@code BacktestEngine} 的推进口径逐字一致
     * （左闭右闭、跳过非交易日、一律按 {@link Market#CN} 的日历）。
     *
     * <p>两者必须同源：一个用日历天、一个按交易日推进，进度就会永远差一截。
     */
    static int tradingDaysBetween(LocalDate from, LocalDate to) {
        return Math.max(1, TradingCalendar.tradingDaysBetween(from, to));
    }

    /**
     * **成功收尾**：改内存状态（DONE），并把"通知"登记为延迟动作。
     *
     * <p>为什么通知不在调用点直接调：那是一次外部广播，SSE 断开或监听器抛错
     * 都不该把一次**已经跑完并落盘**的回测翻成 FAILED。修复前它写在 try 里，
     * 异常会被 catch 抓住，把刚写的 DONE 覆盖成 FAILED —— 结果文件在、状态却是失败。
     *
     * <p>包内可见是为了让测试能在不跑引擎的前提下验证"通知失败不翻状态"这条。
     *
     * @return 写入后的记录（runId 未知时 null）
     */
    Run finishRun(String runId, BacktestResult result, long elapsed, int days, Listener listener) {
        var cur = runs.get(runId);
        Run done = null;
        if (cur != null) {
            done = new Run(cur.runId(), State.DONE, cur.strategyId(),
                cur.from(), cur.to(), 100,
                String.format("区间收益 %.2f%%", result.metrics().totalReturn() * 100),
                elapsed, cur.currentDay(), cur.totalDays(), cur.lastDate());
            runs.put(runId, done);
            persist(done, done.summary());
            LOG.info("Backtest done runId={} strategy={} elapsed={}ms 收益={}%",
                runId, cur.strategyId(), elapsed, result.metrics().totalReturn() * 100);
        }
        // 作用域外 defer 立即执行（测试/无作用域调用时的等价语义）
        com.jujin.freeway.commons.scoped.Defer.defer("notify-done",
            () -> listener.done(runId, result, elapsed, days));
        return done;
    }

    /** 登记一条记录（生产由 {@link #submit} 在起跑前写；测试用它预置运行中状态）。 */
    Run track(Run run) {
        runs.put(run.runId(), run);
        return run;
    }

    /**
     * 请求取消一个仍在跑的 run。真正停下发生在下一个交易日边界；
     * 已结束/不存在的 run 返回 false（调用方据此返回 409/404）。
     */
    public boolean cancel(String runId) {
        var run = runId == null ? null : runs.get(runId);
        boolean local = run != null && run.state() == State.RUNNING;
        if (local) cancelled.add(runId);
        boolean shared = jobs != null && jobs.cancel(runId, "已取消：用户主动停止");
        return local || shared;
    }

    /**
     * 进度快照（未知 runId 返回 null）。
     *
     * <p>本副本还在跑、但共享状态已终态（典型：另一个副本取消了它）—— 以共享为准，
     * 否则取消后仍会显示 RUNNING，直到下一个交易日边界才被发现。
     */
    public Run status(String runId) {
        var local = runId == null ? null : runs.get(runId);
        if (local != null) {
            if (local.state() == State.RUNNING && jobs != null) {
                var shared = jobs.get(runId).orElse(null);
                // 只认"取消"这种明确的外部意图：INTERRUPTED 可能是别的副本启动清理时的误标，
                // 本副本既然还在跑，就以本地为准（下一次进度写入会把共享状态刷回 RUNNING）。
                if (shared != null && JobStore.CANCELLED.equals(shared.state())) {
                    return fromJob(shared);
                }
            }
            return local;
        }
        if (jobs == null) return null;
        return jobs.get(runId).map(BacktestJobService::fromJob).orElse(null);
    }

    /** 正在跑的数量（运维/诊断用）。 */
    public long runningCount() {
        if (jobs != null) {
            return jobs.recent("backtest", 200).stream()
                .filter(j -> JobStore.RUNNING.equals(j.state())).count();
        }
        return runs.values().stream().filter(r -> r.state() == State.RUNNING).count();
    }

    private void persist(Run run, String message) {
        if (jobs == null || run == null) return;
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("strategyId", run.strategyId());
        data.put("from", run.from().toString());
        data.put("to", run.to().toString());
        data.put("currentDay", run.currentDay());
        data.put("totalDays", run.totalDays());
        data.put("lastDate", run.lastDate());
        data.put("elapsedMs", run.elapsedMs());
        jobs.save(new JobStore.Job(run.runId(), "backtest", jobState(run.state()),
            run.percent(), message, data, System.currentTimeMillis(), 0));
    }

    private static String jobState(State state) {
        return switch (state) {
            case RUNNING -> JobStore.RUNNING;
            case DONE -> JobStore.DONE;
            case FAILED -> JobStore.FAILED;
            case CANCELLED -> JobStore.CANCELLED;
        };
    }

    private static Run fromJob(JobStore.Job job) {
        var d = job.data();
        String strategy = String.valueOf(d.getOrDefault("strategyId", ""));
        LocalDate from = LocalDate.parse(String.valueOf(d.getOrDefault("from", "1970-01-01")));
        LocalDate to = LocalDate.parse(String.valueOf(d.getOrDefault("to", "1970-01-01")));
        int current = ((Number) d.getOrDefault("currentDay", 0)).intValue();
        int total = ((Number) d.getOrDefault("totalDays", 0)).intValue();
        long elapsed = ((Number) d.getOrDefault("elapsedMs", 0L)).longValue();
        State state = switch (job.state()) {
            case JobStore.DONE -> State.DONE;
            case JobStore.FAILED -> State.FAILED;
            case JobStore.CANCELLED, JobStore.INTERRUPTED -> State.CANCELLED;
            default -> State.RUNNING;
        };
        return new Run(job.id(), state, strategy, from, to, job.percent(),
            job.message(), elapsed, current, total, String.valueOf(d.getOrDefault("lastDate", "")));
    }
}
