package com.jujin.agent.abilities.backtest;

import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestMetrics;
import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.quant.backtest.PortfolioManagerImpl;
import com.jujin.agent.quant.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.quant.backtest.TimingGate;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.factor.SingleStockEventStudy;
import com.jujin.agent.abilities.diagnosis.DiagnosisRunService;
import com.jujin.agent.abilities.diagnosis.DiagnosisAbility;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 *   <tr><td>{@code list_strategies}</td><td>列出可用策略及其持仓周期/基准/因子权重，并附回测能力边界</td>
 *       <td>agent 必须先知道"有哪些策略"才谈得上选；这是零成本、必答的一步</td></tr>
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
    /** 单票事件研究读日线；测试/裁剪场景可为 null。 */
    private final KlineReadPort klines;
    /** 代码 → 名称；可为 null（名称回退为代码）。 */
    private final StockInfoIndex stockIndex;
    /** runId → 给人读的结果摘要（服务只回结构化结果，文案由本能力负责）。 */
    private final java.util.Map<String, String> summaries = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> elapsedMs = new java.util.concurrent.ConcurrentHashMap<>();
    /** 深挖任务查询/取消/全文；测试/裁剪场景可为 null。 */
    private final DiagnosisRunService diagnosisRuns;
    /** 深挖 run 的持久化查询口；测试/裁剪场景可为 null。 */
    private final RunStore runStore;

    @Inject
    public BacktestAbility(List<StrategyPlugin> strategies,
                           com.jujin.agent.quant.backtest.BacktestJobService jobs,
                           KlineReadPort klines, StockInfoIndex stockIndex,
                           DiagnosisRunService diagnosisRuns, RunStore runStore) {
        this.strategies = strategies == null ? List.of() : List.copyOf(strategies);
        this.jobs = jobs;
        this.klines = klines;
        this.stockIndex = stockIndex;
        this.diagnosisRuns = diagnosisRuns;
        this.runStore = runStore;
    }

    /** 测试/轻量场景：只查能力，不跑回测。 */
    public BacktestAbility(List<StrategyPlugin> strategies,
                           com.jujin.agent.quant.backtest.BacktestJobService jobs,
                           KlineReadPort klines, StockInfoIndex stockIndex) {
        this(strategies, jobs, klines, stockIndex, null, null);
    }

    public BacktestAbility(List<StrategyPlugin> strategies,
                           com.jujin.agent.quant.backtest.BacktestJobService jobs) {
        this(strategies, jobs, null, null, null, null);
    }

    public BacktestAbility(List<StrategyPlugin> strategies) {
        this(strategies, null, null, null, null, null);
    }

    @Override public String id() { return "backtest"; }
    @Override public String name() { return "回测与长任务"; }
    @Override public String description() {
        return "用历史数据检验策略，并统一查询/取消长任务（回测、full 深挖）："
            + "策略与能力边界、提交回测、任务状态/结果/取消。";
    }
    @Override public String whenToUse() {
        return "用户问「这个策略行不行/过去表现如何」「回测一下」时；先 list_strategies 再谈跑";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(listStrategies(), runBacktest(ctx),
            taskStatus(ctx.accountId()), taskResult(ctx.accountId()), taskCancel(ctx.accountId()),
            aiguSignalStudy(
                com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx)));
    }

    // ── list_strategies ─────────────────────────────────────

    Tool listStrategies() {
        return new Tool() {
            @Override public String name() { return "list_strategies"; }
            @Override public String description() {
                return "列出本机可用的投资策略及其口径（id、名称、建议持仓天数、基准指数、因子权重），"
                    + "并附本机回测能力边界（可用区间限制、默认费率、已知限制）。";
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
                var sb = new StringBuilder();
                if (strategies.isEmpty()) {
                    // 空要明说 —— 否则模型会以为"这个系统没有策略"而放弃回测
                    sb.append("未发现任何策略插件（这是部署问题：StrategyPlugin 未被容器注册）\n");
                } else {
                    sb.append("可用策略 ").append(strategies.size()).append(" 个：\n");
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
                }
                sb.append("\n").append(capacityText());
                sb.append("\n如需跑回测：用 run_backtest(strategy, from, to) 提交（起跑即返回 runId），"
                    + "再用 get_task_status(runId) 查结果。");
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
                    + "\n\n提交后用 `get_task_status(runId)` 查；逐日进度在会话事件流里。"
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
                    + "用 get_task_status(runId=\"" + ok.runId() + "\") 查结果；"
                    + "逐日进度在会话事件流里（backtest_day）。";
            }
        };
    }

    // ── 长任务生命周期（回测 + full 深挖）───────────────────

    Tool taskStatus(String accountId) {
        return new Tool() {
            @Override public String name() { return "get_task_status"; }
            @Override public String description() {
                return "查询长任务的进度与结论：支持回测（run_backtest）和 full 深挖"
                    + "（deep_diagnosis depth=full）的 runId。"
                    + "\n\n状态会区分：排队中 / 执行中 / 已完成 / 失败 / 已取消 / 被中断 / 未启动；"
                    + "不要把「被中断」当成「没有风险」。";
            }
            @Override public String whenToUse() {
                return "提交了回测/深挖之后；用户问「跑完了吗/结果如何/卡住了吗」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string",
                        "description", "run_backtest 或 deep_diagnosis(full) 返回的 runId")),
                    "required", List.of("runId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runTaskStatus(accountId, args);
            }
        };
    }

    private ToolResult runTaskStatus(String accountId, Map<String, Object> args) {
        String runId = args.get("runId") == null ? "" : String.valueOf(args.get("runId")).strip();
        if (runId.isEmpty()) return ToolResult.failed("缺少 runId。");
        if (jobs != null) {
            var run = jobs.status(runId);
            if (run != null) return ToolResult.ok(backtestStatus(run));
        }
        try {
            var handle = diagnosisHandle(runId, accountId);
            if (handle != null) {
                return ToolResult.ok(DiagnosisAbility.describe(handle)
                    + "\n完整结果用 get_task_result(runId=" + runId
                    + ", offset=0, maxChars=4000) 分页取；不要把全文塞回上下文。");
            }
        } catch (IllegalArgumentException e) {
            return ToolResult.failed("runId 格式不对：" + e.getMessage());
        }
        return ToolResult.failed("找不到任务 " + runId
            + "（回测句柄在内存里，进程重启后失效；深挖 run 可能已被清理）。");
    }

    private String backtestStatus(BacktestJobService.Run run) {
        String runId = run.runId();
        return switch (run.state()) {
            case RUNNING -> "回测 " + runId + " 仍在运行：约 " + run.percent()
                + "%（策略 " + run.strategyId() + "｜" + run.from() + " ~ " + run.to() + "）";
            case DONE -> summaries.getOrDefault(runId,
                run.summary() == null ? "回测 " + runId + " 已完成" : run.summary());
            case FAILED -> "回测 " + runId + " 失败：" + run.summary();
            case CANCELLED -> "回测 " + runId + " 已取消 —— 结果不采用。";
        };
    }

    Tool taskResult(String accountId) {
        return new Tool() {
            @Override public String name() { return "get_task_result"; }
            @Override public String description() {
                return "按 runId 读取长任务结果：回测返回完成摘要；full 深挖按 offset/maxChars 分页读取全文"
                    + "（默认 4000 字符，单次上限 8000）。"
                    + "\n\n任务仍在运行/失败/取消时明确说明，不把空摘要当成「没有结论」。";
            }
            @Override public String whenToUse() {
                return "get_task_status 显示已完成、且摘要不够（要看回测指标全文/分析师原文）时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "任务 runId"),
                    "offset", Map.of("type", "integer",
                        "description", "从第几个字符开始，默认 0；用返回的 nextOffset 继续"),
                    "maxChars", Map.of("type", "integer",
                        "description", "本次最多取多少字符，默认 4000，上限 8000")),
                    "required", List.of("runId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runTaskResult(accountId, args);
            }
        };
    }

    private ToolResult runTaskResult(String accountId, Map<String, Object> args) {
        String runId = args.get("runId") == null ? "" : String.valueOf(args.get("runId")).strip();
        if (runId.isEmpty()) return ToolResult.failed("缺少 runId。");
        int offset = intArg(args, "offset", 0);
        int maxChars = intArg(args, "maxChars", 4000);
        if (offset < 0) return ToolResult.failed("offset 不能为负数。");
        if (maxChars < 1) return ToolResult.failed("maxChars 必须大于 0。");
        if (maxChars > 8000) maxChars = 8000;

        if (jobs != null) {
            var run = jobs.status(runId);
            if (run != null) {
                return switch (run.state()) {
                    case RUNNING -> ToolResult.ok("回测 " + runId + " 仍在运行（约 " + run.percent()
                        + "%），还没有结果；先用 get_task_status 查进度。");
                    case FAILED -> ToolResult.ok("回测 " + runId + " 失败，没有结果："
                        + (run.summary() == null ? "服务未保留失败摘要" : run.summary()));
                    case CANCELLED -> ToolResult.ok("回测 " + runId + " 已取消，结果不采用。");
                    case DONE -> {
                        String full = summaries.getOrDefault(runId, run.summary());
                        if (full == null || full.isBlank()) {
                            yield ToolResult.failed("回测 " + runId
                                + " 已完成，但服务未保留详细摘要（进程重启或由其他副本管理）。");
                        }
                        int total = full.length();
                        int from = Math.min(offset, total);
                        int to = Math.min(total, from + maxChars);
                        String page = full.substring(from, to);
                        var sb = new StringBuilder();
                        sb.append("回测 ").append(runId).append(" 结果（字符 ").append(from)
                            .append('~').append(to).append(" / 共 ").append(total).append("）\n\n")
                            .append(page);
                        if (to < total) {
                            sb.append("\n\n…（还有 ").append(total - to)
                                .append(" 字符；用 get_task_result(runId=").append(runId)
                                .append(", offset=").append(to).append(") 继续）");
                        }
                        yield ToolResult.ok(sb.toString());
                    }
                };
            }
        }
        try {
            var handle = diagnosisHandle(runId, accountId);
            if (handle != null) {
                if (diagnosisRuns == null) {
                    return ToolResult.failed("深挖结果服务未注入（部署问题）。");
                }
                return ToolResult.ok(diagnosisRuns.resultPage(handle.id(), accountId, offset, maxChars));
            }
        } catch (IllegalArgumentException e) {
            return ToolResult.failed("runId 格式不对：" + e.getMessage());
        }
        return ToolResult.failed("找不到任务 " + runId
            + "（回测句柄在内存里，进程重启后失效；深挖 run 可能已被清理）。");
    }

    Tool taskCancel(String accountId) {
        return new Tool() {
            @Override public String name() { return "cancel_task"; }
            @Override public String description() {
                return "取消一条正在运行的长任务（回测或 full 深挖）。写操作，需要确认。"
                    + "\n\n**停止时机**：回测在当前交易日结束后生效；深挖在下一个节点边界停下"
                    + "（已发出的那一次模型调用会跑完），结果作废。"
                    + "\n\n已结束的任务返回「无需取消」，未知 runId 明确报找不到，不假装成功。";
            }
            @Override public String whenToUse() {
                return "用户明确说「停掉/取消这次回测/深挖」，且能给出 run_backtest 或 deep_diagnosis 返回的 runId 时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "要取消的任务 runId")),
                    "required", List.of("runId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runTaskCancel(accountId, args);
            }
        };
    }

    private ToolResult runTaskCancel(String accountId, Map<String, Object> args) {
        String runId = args.get("runId") == null ? null : String.valueOf(args.get("runId")).strip();
        if (runId == null || runId.isEmpty()) return ToolResult.failed("缺少 runId。");
        if (jobs != null) {
            var run = jobs.status(runId);
            if (run != null) return cancelBacktestRun(runId, run);
        }
        try {
            var handle = diagnosisHandle(runId, accountId);
            if (handle != null) {
                if (diagnosisRuns == null) {
                    return ToolResult.failed("深挖取消服务未注入（部署问题）。");
                }
                boolean cancelled = diagnosisRuns.cancel(handle.id(), accountId,
                    "已取消：agent 按要求停止");
                if (cancelled) {
                    return ToolResult.ok("已取消 run " + handle.id().value()
                        + "：**结果不再采用**。正在跑的任务会在下一个节点边界停下，结论作废。");
                }
                var now = runStore.get(handle.id()).orElse(handle);
                return ToolResult.failed("没有取消：" + DiagnosisAbility.describe(now)
                    + "\n（已结束的任务无法取消）");
            }
        } catch (IllegalArgumentException e) {
            return ToolResult.failed("runId 格式不对：" + e.getMessage());
        }
        return ToolResult.failed("找不到任务 " + runId
            + "（回测句柄在内存里，进程重启后失效；深挖 run 可能已被清理）。");
    }

    private ToolResult cancelBacktestRun(String runId, BacktestJobService.Run run) {
        if (run.state() != BacktestJobService.State.RUNNING) {
            return ToolResult.ok("回测 " + runId + " 已结束（" + run.state() + "），无需取消；结果"
                + (run.state() == BacktestJobService.State.CANCELLED
                    ? "不采用。" : "可用 get_task_result 查看。"));
        }
        if (jobs == null) return ToolResult.failed("回测引擎未就绪（部署问题）：BacktestJobService 未注入。");
        boolean accepted;
        try {
            accepted = jobs.cancel(runId);
        } catch (RuntimeException e) {
            return ToolResult.failed("取消回测失败：" + e.getMessage());
        }
        if (!accepted) {
            var after = jobs.status(runId);
            if (after != null && after.state() != BacktestJobService.State.RUNNING) {
                return ToolResult.ok("回测 " + runId + " 刚刚结束（" + after.state() + "），未再发起取消。");
            }
            return ToolResult.failed("取消请求未被接受（回测 " + runId + " 可能由其他副本管理）。");
        }
        return ToolResult.ok("已请求取消回测 " + runId + "。停止在下一个交易日边界生效"
            + "（当前交易日会跑完，不会立刻中断），结果不采用；"
            + "可用 get_task_status 确认最终状态。");
    }

    private RunHandle diagnosisHandle(String runId, String accountId) {
        if (runStore == null) return null;
        var id = RunId.of(runId);
        return runStore.get(id)
            .filter(h -> accountId != null && accountId.equals(h.accountId()))
            .orElse(null);
    }

    // ── aigu_signal_study ────────────────────────────────────

    /**
     * 单票事件研究 —— 组合回测回答不了的那类问题：
     * 「这只票过去每次 R2 买点之后，5/20/60 日走势如何」。
     *
     * <p>只读历史日线，结果是一段**描述统计**（样本数、胜率、平均/中位收益、
     * 相对 000905 的超额、20 日 MAE），不构成预测；样本天然很少，输出里必须写明。
     */
    Tool aiguSignalStudy(Market market) {
        return new Tool() {
            @Override public String name() { return "aigu_signal_study"; }
            @Override public String description() {
                return "艾古信号研究：在指定区间扫描一只 A 股触发的艾古信号（R1/R2/R3/R4/R5/R6/R7"
                    + " 或任意买点），统计之后 5/20/60 个交易日的收益、相对 000905 的超额、"
                    + "20 日 MAE 与胜率，并列出每次事件。"
                    + "\n\n**与 run_backtest 的区别**：run_backtest 是策略级组合回测，不接受单只代码；"
                    + "本工具只看一只票的艾古信号后验，不建组合、不计费用。"
                    + "\n\n**与 stock_event_research 的区别**：后者研究公告/新闻事件，本工具研究艾古技术信号。"
                    + "\n\n**口径**：收益=事件日收盘→第 N 个交易日收盘；超额=个股−基准；"
                    + "MAE=窗口内最低价相对事件日收盘的最大不利幅度；胜率不是概率。";
            }
            @Override public String whenToUse() {
                return "用户问「这只票历史上出现某艾古信号后涨得怎样」「单票信号研究」时；"
                    + "组合策略回测用 run_backtest，公告/新闻事件用 stock_event_research";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码，如 600519"),
                    "event", Map.of("type", "string",
                        "enum", SingleStockEventStudy.EVENTS,
                        "description", "事件：r1–r7 对应艾古通道，aigu_buy 为任意买点（默认 aigu_buy）"),
                    "from", Map.of("type", "string",
                        "description", "起始日 YYYY-MM-DD（可选，默认 to 往前 3 年）"),
                    "to", Map.of("type", "string",
                        "description", "截止日 YYYY-MM-DD（可选，默认最近交易日）"),
                    "maxEvents", Map.of("type", "integer",
                        "description", "明细最多列几次最近事件（默认 20，最大 100；不影响统计）")),
                    "required", List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runEventStudy(market, args);
            }
        };
    }

    private ToolResult runEventStudy(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("aigu_signal_study 只支持 CN 市场（艾古规则与 000905 基准都是 A 股口径）；"
                + "当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（部署问题）：KlineReadPort 未注入。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");

        String eventId = args.get("event") == null ? "aigu_buy"
            : String.valueOf(args.get("event")).strip().toLowerCase(Locale.ROOT);
        if (!SingleStockEventStudy.EVENTS.contains(eventId)) {
            return ToolResult.failed("未知事件：" + eventId + "（可选："
                + String.join(", ", SingleStockEventStudy.EVENTS) + "）。");
        }

        LocalDate from, to;
        try {
            to = parseDateArg(args.get("to"));
            from = parseDateArg(args.get("from"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (to == null) to = lastTradingDay(LocalDate.now());
        if (from == null) from = to.minusYears(3);
        if (!to.isAfter(from)) return ToolResult.failed("截止日必须晚于起始日。");
        if (from.plusYears(MAX_YEARS).isBefore(to)) {
            return ToolResult.failed("区间过长（上限 " + MAX_YEARS + " 年）—— 请缩短，或分段跑。");
        }
        int maxEvents = intArg(args, "maxEvents", 20);
        if (maxEvents < 1) return ToolResult.failed("maxEvents 必须 >= 1。");
        if (maxEvents > 100) maxEvents = 100;

        List<KLineBar> bars;
        List<KLineBar> bench;
        try {
            // 回看 400 个自然日（≥60 根 + R4 形态窗口）；尾部 120 天覆盖 60 日的前向收益。
            bars = klines.query(code, Market.CN, KlinePeriod.DAILY,
                from.minusDays(400), to.plusDays(120));
            bench = klines.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
                from.minusDays(30), to.plusDays(120));
        } catch (RuntimeException e) {
            return ToolResult.failed("读取日线失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (bars.isEmpty()) {
            return ToolResult.failed("没有 " + code + " 的日线数据（代码不存在，或数据未覆盖 " + from + " ~ " + to + "）。");
        }
        if (bars.size() < 60) {
            return ToolResult.failed(code + " 可用日线只有 " + bars.size()
                + " 根（需要至少 60 根）。请缩短区间或先补数据。");
        }

        var study = SingleStockEventStudy.run(eventId, bars, bench, from, to);
        String name = code;
        if (stockIndex != null) {
            var identity = stockIndex.getIdentity(code);
            if (identity != null) name = identity.name();
        }

        var sb = new StringBuilder();
        sb.append("艾古信号研究：").append(code).append(" ").append(name)
            .append(" · ").append(eventLabel(eventId)).append("\n");
        sb.append("区间：").append(from).append(" ~ ").append(to)
            .append("｜可判定交易日 ").append(study.scanDays())
            .append("｜事件 ").append(study.events().size()).append(" 次\n");

        if (study.scanDays() == 0) {
            sb.append("\n区间内没有可判定的交易日：该票在此区间不足 60 根日线，或区间太短。");
            return ToolResult.ok(sb.toString());
        }
        if (study.events().isEmpty()) {
            sb.append("\n区间内没有触发该事件。可以换一个事件（如 aigu_buy）、放宽区间，"
                + "或先用 deep_diagnosis 看当前结构。");
            return ToolResult.ok(sb.toString());
        }

        sb.append("\n前向表现：\n");
        for (var s : study.stats()) {
            sb.append(s.horizon()).append(" 日：样本 ").append(s.samples())
                .append(" · 胜率 ").append(rate(s.winRate()))
                .append(" · 平均 ").append(pct(s.mean()))
                .append(" · 中位 ").append(pct(s.median()))
                .append(" · 平均超额 ").append(s.excessSamples() == 0 ? "—" : pct(s.meanExcess()))
                .append(" · 中位超额 ").append(s.excessSamples() == 0 ? "—" : pct(s.medianExcess()))
                .append('\n');
        }
        sb.append("20 日 MAE：平均 ").append(pct(study.meanMae()))
            .append(" · 中位 ").append(pct(study.medianMae()))
            .append("（样本 ").append(study.maeSamples()).append("）\n");

        int show = Math.min(maxEvents, study.events().size());
        var recent = study.events().subList(study.events().size() - show, study.events().size());
        sb.append("\n事件明细（最近 ").append(show).append(" 次，按时间升序）：\n");
        for (var e : recent) {
            sb.append(e.date()).append(" 收").append(price(e.close()))
                .append(" 强").append(Math.round(e.strength()))
                .append(" 止损").append(price(e.stopLoss())).append(" |")
                .append(" 5日").append(pct(e.fwd5()))
                .append(" 20日").append(pct(e.fwd20()));
            if (e.excess20() != null) sb.append("(超").append(pct(e.excess20())).append(")");
            sb.append(" 60日").append(pct(e.fwd60()))
                .append(" MAE20 ").append(pct(e.mae20())).append('\n');
        }
        if (study.events().size() > show) {
            sb.append("另有 ").append(study.events().size() - show).append(" 次较早事件未列出（已计入统计）。\n");
        }

        sb.append("\n说明：事件定义来自艾古规则引擎（与选股/诊断同源），只做历史描述，不构成预测；"
            + "收益按收盘价、未计费用与滑点；超额基准 000905"
            + (bench.isEmpty() ? "（当前缺基准日线，超额列不可用）" : "")
            + "；样本少时结论不稳健。");
        if ("r1".equals(eventId)) {
            sb.append("\nR1 是回避信号：正收益表示“事后看该回避错过了上涨”，负收益表示回避有效。");
        }
        return ToolResult.ok(sb.toString());
    }

    private static String eventLabel(String id) {
        return switch (id) {
            case "r1" -> "R1 空头震荡（回避信号）";
            case "r2" -> "R2 阳现反转买点";
            case "r3" -> "R3 洗盘结束买点";
            case "r4" -> "R4 双底确认买点";
            case "r5" -> "R5 三浪+逆击买点";
            case "r6" -> "R6 次新股买点";
            case "r7" -> "R7 强势延续买点";
            default -> "任意艾古买点（R2–R7）";
        };
    }

    private static LocalDate parseDateArg(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式必须是 YYYY-MM-DD（收到 " + s + "）。");
        }
    }

    private static LocalDate lastTradingDay(LocalDate from) {
        LocalDate d = from;
        for (int i = 0; i < 10 && !TradingCalendar.isTradingDay(d, Market.CN); i++) {
            d = d.minusDays(1);
        }
        return d;
    }

    private static String normalizeCode(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip().toUpperCase(Locale.ROOT)
            .replaceAll("^(SH|SZ|BJ)", "")
            .replaceAll("\\.(SH|SZ|BJ)$", "");
        return s.matches("\\d{6}") ? s : null;
    }

    private static int intArg(Map<String, Object> args, String key, int def) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v).strip()); }
            catch (NumberFormatException ignored) { /* fall through */ }
        }
        return def;
    }

    private static String pct(Double v) {
        return v == null || !Double.isFinite(v) ? "—"
            : String.format(Locale.ROOT, "%+.1f%%", v * 100);
    }

    private static String rate(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    private static String price(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.2f", v) : "—";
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

    // ── 回测能力边界（并入 list_strategies）─────────────────

    private String capacityText() {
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
}
