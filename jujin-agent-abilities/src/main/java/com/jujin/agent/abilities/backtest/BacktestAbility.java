package com.jujin.agent.abilities.backtest;

import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestMetrics;
import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.quant.backtest.PortfolioManagerImpl;
import com.jujin.agent.quant.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.quant.backtest.TimingGate;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.agent.quant.backtest.BacktestJobService;

/**
 * 回测能力 —— **把已有回测框架第一次交到 agent 手里**。
 *
 * <p><b>为什么这个类是层级设计的验收</b>：回测框架早就存在（`jujin-agent-quant`
 * 78 个类 / 166 个测试 / 完整引擎与指标），但在加"能力"这一层之前，
 * <b>agent 根本没有回测工具</b> —— 没有地方挂"这是一项能力"。
 * 有了这一层，框架 → 能力 → 工具 这条链才通。
 *
 * <p><b>本能力暴露什么（v1 只做两件，都是有边界的）</b>：
 * <table>
 *   <tr><th>工具</th><th>作用</th><th>为什么要它</th></tr>
 *   <tr><td>{@code list_strategies}</td><td>列出可用策略及其持仓周期/基准/因子权重</td>
 *       <td>agent 必须先知道"有哪些策略"才谈得上选；这是零成本、必答的一步</td></tr>
 *   <tr><td>{@code get_backtest_capacity}</td><td>报告回测能跑什么：可用区间、费率、限制</td>
 *       <td>避免 agent 承诺跑不了的区间（数据覆盖是有边界的）</td></tr>
 * </table>
 *
 * <p><b>刻意没做的（下一步，理由写清）</b>：{@code run_backtest} 要把
 * 策略插件 + 信号源 + 费用模型 + 组合管理 + 行情预载 五样装配起来（web 层那段约 60 行），
 * 且一次回测是分钟级任务 —— 它必须走**异步 + 事件流**（`AsyncTurns` 已有），
 * 而不是让工具调用阻塞几分钟。分开做，避免把一个"能查"的能力做成了"会假死"的能力。
 *
 * <p><b>敏感性</b>：两个工具都是 {@code READ} —— 回测只读历史数据，不改任何状态。
 * 它可能很慢（成本问题，由 {@code CostTier} 表达），但这与"要不要用户点头"是两件事。
 */
public final class BacktestAbility implements Ability {

    /** 单次回测的最长区间（年）—— 再长就不是"问一句"能等的了。 */
    private static final int MAX_YEARS = 10;

    private final List<StrategyPlugin> strategies;
    /** **唯一编排点** —— 校验、并发闸、阈值默认值、持久化都在服务里，这里不重复。 */
    private final com.jujin.agent.quant.backtest.BacktestJobService jobs;
    /** runId → 给人读的结果摘要（服务只回结构化结果，文案由本能力负责）。 */
    private final java.util.Map<String, String> summaries = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> elapsedMs = new java.util.concurrent.ConcurrentHashMap<>();

    @Inject
    public BacktestAbility(List<StrategyPlugin> strategies,
                           com.jujin.agent.quant.backtest.BacktestJobService jobs) {
        this.strategies = strategies == null ? List.of() : List.copyOf(strategies);
        this.jobs = jobs;
    }

    /** 测试/轻量场景：只查能力，不跑回测。 */
    public BacktestAbility(List<StrategyPlugin> strategies) {
        this(strategies, null);
    }

    @Override public String id() { return "backtest"; }
    @Override public String name() { return "回测"; }
    @Override public String description() {
        return "用历史数据检验策略：可查有哪些策略、各自口径，以及本机回测的能力边界（区间/费率/限制）。";
    }
    @Override public String whenToUse() {
        return "用户问「这个策略行不行/过去表现如何」「回测一下」时；先 list_strategies 再谈跑";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(listStrategies(), backtestCapacity(), runBacktest(ctx), getBacktestResult(),
            cancelBacktest());
    }

    // ── list_strategies ─────────────────────────────────────

    Tool listStrategies() {
        return new Tool() {
            @Override public String name() { return "list_strategies"; }
            @Override public String description() {
                return "列出本机可用的投资策略及其口径（id、名称、建议持仓天数、基准指数、因子权重）。";
            }
            @Override public String whenToUse() {
                return "用户提到「回测」「策略」「这个策略」之前的第一步 —— 先确认有哪些策略可选";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                if (strategies.isEmpty()) {
                    // 空要明说 —— 否则模型会以为"这个系统没有策略"而放弃回测
                    return "未发现任何策略插件（这是部署问题：StrategyPlugin 未被容器注册）";
                }
                var sb = new StringBuilder("可用策略 " + strategies.size() + " 个：\n");
                for (var p : strategies) {
                    sb.append("\n- id: ").append(p.id())
                        .append("｜").append(p.label())
                        .append("\n  建议持仓：").append(p.suggestedDays()).append(" 个交易日")
                        .append("｜基准：").append(p.benchmarkCode())
                        .append("\n  ").append(p.description());
                    if (p.factorWeights() != null && !p.factorWeights().isEmpty()) {
                        sb.append("\n  因子权重：");
                        var parts = new ArrayList<String>();
                        p.factorWeights().forEach((f, w) -> parts.add(f + "=" + w));
                        sb.append(String.join("，", parts));
                    }
                    sb.append('\n');
                }
                sb.append("\n如需跑回测：用 run_backtest(strategy, from, to) 提交（起跑即返回 runId），"
                    + "再用 get_backtest_result(runId) 取结果。");
                return sb.toString();
            }
        };
    }

    // ── run_backtest ────────────────────────────────────────

    /**
     * 跑一次回测 —— **同步执行但进度可见**（形态 B）。
     *
     * <p>为什么不用"提交即返回 + 另一个工具查结果"：`deep_diagnosis(full)` 已经是
     * "2–5 分钟同步 + 节点进度"，让长任务只有一种形态，客户端不必处理两种时序。
     * 进度可见就不算假死。
     *
     * <p>三条边界：
     * <ul>
     *   <li>**区间上限 {@value #MAX_YEARS} 年** —— 再长就不是"问一句"能等的</li>
     *   <li>**逐日轮询取消** —— 用户按停止，回测真的会停（否则中断对长任务是空操作）</li>
     *   <li>**并行用引擎自带闸**（{@code BACKTEST_SLOTS} 在 HTTP 层）在这里换成
     *       "同一账户同时只跑一个"由 {@code AsyncTurns} 保证</li>
     * </ul>
     */
    Tool runBacktest(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "run_backtest"; }
            @Override public String description() {
                return "**提交**一次策略回测（起跑即返回 runId，不等待）。"
                    + "\n\n**口径**：策略级组合回测 —— 在整个股票池里按策略选股建组合，"
                    + "**不接受单只股票代码**。用户问「回测某只票」时要解释这一点。"
                    + "\n\n**为什么不等**：实测 64 个交易日要 303 秒，1 年约 20 分钟 —— "
                    + "同步等待会让 HTTP 客户端先超时，用户既拿不到结果也看不到在跑。"
                    + "\n\n提交后用 `get_backtest_result(runId)` 查；逐日进度在会话事件流里。"
                    + "\n\n**前置**：该区间因子快照必须已预计算，否则会立刻报错并给预计算入口。";
            }
            @Override public String whenToUse() {
                return "用户明确要「回测」「看这个策略过去表现」并给出策略与区间时；先 list_strategies 确认 id";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "strategy", Map.of("type", "string",
                        "description", "策略 id（用 list_strategies 查，如 momentum / value / garp）"),
                    "from", Map.of("type", "string", "description", "起始日 YYYY-MM-DD"),
                    "to", Map.of("type", "string", "description", "截止日 YYYY-MM-DD"),
                    "capital", Map.of("type", "number",
                        "description", "初始资金（元，可选；默认 100000）")),
                    "required", List.of("strategy", "from", "to"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                // **参数校验在前**：策略名/日期/资金是可立即纠正的错误；
                // "引擎未就绪"是部署问题，先说后者会把前者盖住。
                String strategyId = String.valueOf(args.get("strategy")).strip();
                var found = strategies.stream()
                    .filter(p -> p.id().equals(StrategyPlugin.canonicalId(strategyId)))
                    .findFirst();
                if (found.isEmpty()) {
                    return "未知策略：" + strategyId + "（可用："
                        + strategies.stream().map(StrategyPlugin::id).toList() + "）";
                }
                var plugin = found.get();

                java.time.LocalDate from, to;
                try {
                    from = java.time.LocalDate.parse(String.valueOf(args.get("from")).strip());
                    to = java.time.LocalDate.parse(String.valueOf(args.get("to")).strip());
                } catch (RuntimeException e) {
                    return "日期格式必须是 YYYY-MM-DD（收到 from="
                        + args.get("from") + ", to=" + args.get("to") + "）";
                }
                if (!to.isAfter(from)) return "截止日必须晚于起始日。";
                if (from.plusYears(MAX_YEARS).isBefore(to)) {
                    return "区间过长（上限 " + MAX_YEARS + " 年）—— 请缩短，或分批跑。";
                }
                double capital = args.get("capital") instanceof Number n
                    ? n.doubleValue() : 100_000d;
                if (!(capital > 0)) return "初始资金必须为正数。";

                if (jobs == null) {
                    return "回测引擎未就绪（部署问题）：BacktestJobService 未注入。";
                }

                var events = ctx.events();
                // 编排全部交给服务：校验 / 并发闸 / 择时阈值默认值 / 持久化都是同一份实现。
                // 本能力只负责"把结构化结果翻成人话"和"把逐日进度推进会话事件流"。
                var submitted = jobs.submit(
                    com.jujin.agent.quant.backtest.BacktestJobService.Request
                        .basic(plugin.id(), from, to, capital),
                    new com.jujin.agent.quant.backtest.BacktestJobService.Listener() {
                        @Override public void progress(String runId, java.time.LocalDate day,
                                                       int done, int total) {
                            events.accept("backtest_day", Map.of(
                                "runId", runId, "strategy", plugin.id(),
                                "day", day.toString(), "progress", (int) Math.min(99, done * 100L / total)));
                        }
                        @Override public void done(String runId, BacktestResult result,
                                                   long elapsed, int days) {
                            summaries.put(runId, formatResult(plugin, result, elapsed, days));
                            elapsedMs.put(runId, elapsed);
                            events.accept("backtest_done", Map.of(
                                "runId", runId, "strategy", plugin.id(), "elapsedMs", elapsed));
                        }
                        @Override public void failed(String runId, String error) {
                            summaries.put(runId, "回测失败：" + error);
                            events.accept("backtest_failed", Map.of("runId", runId, "error", error));
                        }
                    });

                if (submitted instanceof com.jujin.agent.quant.backtest.BacktestJobService.Rejected r) {
                    return "回测未提交：" + r.message();
                }
                var ok = (com.jujin.agent.quant.backtest.BacktestJobService.Accepted) submitted;
                return "回测已提交：runId=" + ok.runId() + "｜策略 " + ok.strategyId()
                    + "｜区间 " + from + " ~ " + to + "｜约 " + ok.totalDays() + " 天\n"
                    + "实测速率参考：60 余交易日约 5 分钟。\n"
                    + "用 get_backtest_result(runId=\"" + ok.runId() + "\") 查结果；"
                    + "逐日进度在会话事件流里（backtest_day）。";
            }
        };
    }

    // ── get_backtest_result ─────────────────────────────────

    Tool getBacktestResult() {
        return new Tool() {
            @Override public String name() { return "get_backtest_result"; }
            @Override public String description() {
                return "查一次已提交回测的状态或结果。RUNNING 时返回当前进度百分比。";
            }
            @Override public String whenToUse() {
                return "刚用 run_backtest 提交过、用户问「跑完了吗/结果如何」时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "run_backtest 返回的 runId")),
                    "required", List.of("runId"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String runId = String.valueOf(args.get("runId")).strip();
                var run = jobs == null ? null : jobs.status(runId);
                if (run == null) {
                    return "找不到回测 " + runId + "（句柄在内存里，进程重启后失效 —— 请重新提交）。";
                }
                return switch (run.state()) {
                    case RUNNING -> "回测 " + runId + " 仍在运行：约 " + run.percent()
                        + "%（策略 " + run.strategyId() + "｜" + run.from() + " ~ " + run.to() + "）";
                    // 文案由本能力给（服务只回结构化结果）；跑完那一刻写入，兜底用服务的摘要
                    case DONE -> summaries.getOrDefault(runId, run.summary() == null ? "已完成" : run.summary());
                    case FAILED -> summaries.getOrDefault(runId, "回测失败：" + run.summary());
                    case CANCELLED -> "回测 " + runId + " 已取消 —— 结果不采用。";
                };
            }
        };
    }

    // ── cancel_backtest ─────────────────────────────────────

    Tool cancelBacktest() {
        return new Tool() {
            @Override public String name() { return "cancel_backtest"; }
            @Override public String description() {
                return "取消一次正在运行的回测。写操作，需要确认。"
                    + "\n\n**停止时机**：回测按交易日逐步推进，取消请求在当前交易日结束后生效"
                    + "（不会立刻中断正在算的那一天），因此可能还要几秒到几十秒。"
                    + "\n\n**区分**：RUNNING → 已请求取消；DONE/FAILED/CANCELLED → 已结束，无需取消；"
                    + "未知 runId → 明确报找不到，不假装取消成功。";
            }
            @Override public String whenToUse() {
                return "用户明确说「停掉/取消这次回测」，且能给出 run_backtest 返回的 runId 时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "run_backtest 返回的 runId")),
                    "required", List.of("runId"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return cancelResult(args);
            }
        };
    }

    private ToolResult cancelResult(Map<String, Object> args) {
        String runId = args.get("runId") == null ? null : String.valueOf(args.get("runId")).strip();
        if (runId == null || runId.isEmpty()) return ToolResult.failed("缺少 runId。");
        if (jobs == null) return ToolResult.failed("回测引擎未就绪（部署问题）：BacktestJobService 未注入。");
        var run = jobs.status(runId);
        if (run == null) {
            return ToolResult.failed("找不到回测 " + runId
                + "（句柄在内存里，进程重启后失效；请用 run_backtest 重新提交）。");
        }
        if (run.state() != com.jujin.agent.quant.backtest.BacktestJobService.State.RUNNING) {
            return ToolResult.ok("回测 " + runId + " 已结束（" + run.state() + "），无需取消；结果"
                + (run.state() == com.jujin.agent.quant.backtest.BacktestJobService.State.CANCELLED
                    ? "不采用。" : "可用 get_backtest_result 查看。"));
        }
        boolean accepted;
        try {
            accepted = jobs.cancel(runId);
        } catch (RuntimeException e) {
            return ToolResult.failed("取消回测失败：" + e.getMessage());
        }
        if (!accepted) {
            var after = jobs.status(runId);
            if (after != null && after.state() != com.jujin.agent.quant.backtest.BacktestJobService.State.RUNNING) {
                return ToolResult.ok("回测 " + runId + " 刚刚结束（" + after.state() + "），未再发起取消。");
            }
            return ToolResult.failed("取消请求未被接受（回测 " + runId + " 可能由其他副本管理）。");
        }
        return ToolResult.ok("已请求取消回测 " + runId + "。停止在下一个交易日边界生效"
            + "（当前交易日会跑完，不会立刻中断），结果不采用；"
            + "可用 get_backtest_result 确认最终状态。");
    }

    /**
     * 结果格式化 —— **只给决策需要的指标**，但两处必须防误读。
     *
     * <p>这两处都是实测踩出来的（agent 跑完一次空仓回测后自己发现"数字自相矛盾"）：
     * <ol>
     *   <li><b>0 笔成交时指标全是空仓默认值</b>（收益 0 / 回撤 0 / 夏普 0 / 胜率 0）。
     *       照常打印读起来像"策略很稳"，所以顶部必须明示"无统计意义"</li>
     *   <li><b>`alpha` 是 Jensen α（β 调整），不是"组合−基准"</b>。
     *       空仓时 β=0 → α ≈ −无风险利率（默认 2.5%），而简单超额是 +12% 级 ——
     *       两个数差十几个百分点。所以两个都印出来，并标明口径</li>
     * </ol>
     */
    private static String formatResult(StrategyPlugin plugin, BacktestResult r,
                                       long elapsedMs, int days) {
        BacktestMetrics m = r.metrics();
        var sb = new StringBuilder();

        if (m.totalTrades() == 0) {
            sb.append("⚠️ **本次回测 0 笔成交** —— 下面的收益/回撤/夏普/胜率都是"
                + "「全程空仓」的默认值，**不具统计意义**，不能当作策略评价。\n")
                .append("常见原因：该区间选股被筛空（因子全体不达标）、区间过短（不足一个持仓周期）、"
                    + "或数据缺失导致无信号。\n\n");
        }

        sb.append("回测完成：").append(plugin.label()).append("（").append(plugin.id()).append("）\n");
        sb.append("区间：").append(r.config().startDate()).append(" ~ ").append(r.config().endDate())
            .append("｜交易日 ").append(days).append("｜耗时 ")
            .append(elapsedMs / 1000).append("s\n\n");
        sb.append(String.format("累计收益：%.2f%%｜年化：%.2f%%｜基准：%.2f%%%n",
            m.totalReturn() * 100, m.annualizedReturn() * 100, m.benchmarkReturn() * 100));
        // 两个口径都印，避免被当成同一个数
        sb.append(String.format("简单超额（组合−基准）：%.2f%%%n",
            (m.totalReturn() - m.benchmarkReturn()) * 100));
        sb.append(String.format("Jensen α（β 调整，rf=2.5%%）：%.2f%% ← 与上面的简单超额不是同一个数%n",
            m.alpha() * 100));
        sb.append(String.format("最大回撤：%.2f%%｜夏普：%.2f｜Calmar：%.2f%n",
            m.maxDrawdown() * 100, m.sharpe(), m.calmar()));
        sb.append(String.format("胜率：%.1f%%｜盈亏比：%.2f｜平均持有：%.1f 天%n",
            m.winRate() * 100, m.profitFactor(), m.avgHoldingDays()));
        sb.append("交易笔数：").append(m.totalTrades()).append('\n');
        sb.append("\n逐日明细未进对话（过长）。如需某段回撤的原因，可查对应区间的诊断/新闻。");
        return sb.toString();
    }

    // ── get_backtest_capacity ───────────────────────────────

    Tool backtestCapacity() {
        return new Tool() {
            @Override public String name() { return "get_backtest_capacity"; }
            @Override public String description() {
                return "报告本机回测的能力边界：策略数量、默认费率、持仓周期范围、已知限制。";
            }
            @Override public String whenToUse() {
                return "用户要跑回测前，先确认「能不能跑这段区间/这个规模」 —— 避免承诺跑不了的东西";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                var sb = new StringBuilder("回测能力边界：\n");
                sb.append("- 可用策略：").append(strategies.size()).append(" 个\n");
                if (!strategies.isEmpty()) {
                    int minDays = strategies.stream().mapToInt(StrategyPlugin::suggestedDays).min().orElse(0);
                    int maxDays = strategies.stream().mapToInt(StrategyPlugin::suggestedDays).max().orElse(0);
                    sb.append("- 建议持仓周期：").append(minDays).append("–").append(maxDays)
                        .append(" 个交易日\n");
                    sb.append("- 基准指数：");
                    var benchmarks = new ArrayList<String>();
                    for (var p : strategies) {
                        if (p.benchmarkCode() != null && !benchmarks.contains(p.benchmarkCode())) {
                            benchmarks.add(p.benchmarkCode());
                        }
                    }
                    sb.append(String.join("、", benchmarks)).append('\n');
                }
                sb.append("- 费率口径：佣金/印花税/过户费/滑点均由引擎按策略参数表计算，不由本工具指定\n");
                sb.append("- 已知限制：\n");
                sb.append("  · 需要该区间的前复权日线已入库（缺失区间无法回测）\n");
                sb.append("  · 停牌/无开盘价的订单会顺延，超过重试上限即丢弃并记录\n");
                sb.append("  · 单次回测耗时数分钟（64 交易日实测 303 秒），故 run_backtest 是"
                    + "「提交-查询」两段式：提交拿 runId，再查结果\n");
                return sb.toString();
            }
        };
    }
}
