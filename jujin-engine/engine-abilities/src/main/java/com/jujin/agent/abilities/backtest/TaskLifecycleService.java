package com.jujin.agent.abilities.backtest;

import com.jujin.agent.abilities.diagnosis.DiagnosisAbility;
import com.jujin.agent.assess.run.DiagnosisRunService;
import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.quant.backtest.BacktestJobService;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;

import java.util.List;
import java.util.Map;

/** get_task_status / get_task_result / cancel_task：回测与 full 深挖的统一生命周期。 */
final class TaskLifecycleService {

    private final BacktestJobService jobs;
    private final DiagnosisRunService diagnosisRuns;
    private final RunStore runStore;
    private final Map<String, String> summaries;

    TaskLifecycleService(BacktestJobService jobs, DiagnosisRunService diagnosisRuns,
                         RunStore runStore, Map<String, String> summaries) {
        this.jobs = jobs;
        this.diagnosisRuns = diagnosisRuns;
        this.runStore = runStore;
        this.summaries = summaries;
    }

    // ── 长任务生命周期（回测 + full 深挖）───────────────────

    Tool taskStatus(String accountId) {
        return new Tool() {
            @Override public String name() { return "get_task_status"; }
            @Override public String description() {
                return "查询长任务的进度与结论：支持回测（run_backtest）和深挖"
                    + "（deep_diagnosis depth=full/agent）的 runId。"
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
                        "description", "run_backtest 或 deep_diagnosis(full/agent) 返回的 runId")),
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
                return "按 runId 读取长任务结果：回测返回完成摘要；full/agent 深挖按 offset/maxChars"
                    + " 分页读取全文（默认 4000 字符，单次上限 8000）。"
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
        Object rawOffset = args.get("offset");
        Object rawMaxChars = args.get("maxChars");
        Integer parsedOffset = rawOffset == null || String.valueOf(rawOffset).isBlank()
            ? Integer.valueOf(0) : ToolArgs.intOrNull(rawOffset);
        Integer parsedMaxChars = rawMaxChars == null || String.valueOf(rawMaxChars).isBlank()
            ? Integer.valueOf(4000) : ToolArgs.intOrNull(rawMaxChars);
        if (parsedOffset == null || parsedMaxChars == null) {
            return ToolResult.failed("offset/maxChars 必须是整数；offset 默认 0，maxChars 默认 4000。");
        }
        int offset = parsedOffset;
        int maxChars = parsedMaxChars;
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
                            // durable runner 完成时不会回到 API 进程的 summaries map；
                            // 但没有摘要不等于没有结果，先查共享结果存储。
                            var stored = jobs.resultJson(runId);
                            if (stored != null && !stored.isBlank()) {
                                yield ToolResult.ok("回测 " + runId + " 完整结果：\n" + stored);
                            }
                        }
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
                return "取消一条正在运行的长任务（回测或 full/agent 深挖）。写操作，需要确认。"
                    + "\n\n**停止时机**：回测在当前交易日结束后生效；full DAG 在下一个节点边界停下；"
                    + "agent 模式立即落取消终态并丢弃结果，但已经发出的模型调用可能继续到当前轮结束。"
                    + "结果一律作废。"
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

}
