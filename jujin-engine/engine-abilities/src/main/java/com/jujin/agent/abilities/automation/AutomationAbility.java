package com.jujin.agent.abilities.automation;

import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 定时任务 —— 让用户说一句就有一条自动化。 */
public final class AutomationAbility implements Ability {

    /** 存储与执行由 app 侧提供（abilities 不依赖 app）。 */
    public interface Schedules {
        String create(String accountId, String name, String prompt, String cron);
        List<String> list(String accountId);
        boolean cancel(String accountId, String id);

        /** 用户显式暂停：保留任务与历史，只是不再按 cron 触发；默认不支持，实现应覆盖。 */
        default boolean pause(String accountId, String id) {
            return false;
        }

        /** 自动停用/手动暂停后的显式恢复；默认不支持，调度任务实现应覆盖。 */
        default boolean resume(String accountId, String id) {
            return false;
        }

        enum RunOutcome { STARTED, NOT_FOUND, ACCOUNT_MISSING, BUSY, UNSUPPORTED }

        record RunResult(RunOutcome outcome, String message) {
            public boolean accepted() { return outcome == RunOutcome.STARTED; }
        }

        /**
         * 手动运行一次已有任务（异步）。默认不支持；ScheduleService 覆盖。
         *
         * <p>不改变 cron 下次触发时间，结果写入任务运行历史。
         */
        default RunResult run(String accountId, String id) {
            return new RunResult(RunOutcome.UNSUPPORTED, "当前调度实现不支持手动运行。");
        }
    }

    private final Schedules schedules;

    @Inject
    public AutomationAbility(Schedules schedules) {
        this.schedules = schedules;
    }

    @Override public String id() { return "automation"; }
    @Override public String name() { return "定时任务"; }
    @Override public String description() {
        return "按用户口述创建/查看/取消定时任务：到点自动跑一轮分析并把结果存下来。";
    }
    @Override public String whenToUse() {
        return "用户说「每天/每周…把…发我」「以后定时帮我盯…」「取消那个提醒」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        final String accountId = ctx.accountId();
        return List.of(createTool(accountId), listTool(accountId), cancelTool(accountId),
            setEnabledTool(accountId), runTool(accountId));
    }

    private Tool createTool(String accountId) {
        return new Tool() {
            @Override public String name() { return "schedule_create"; }
            @Override public String description() {
                return "创建一条定时任务：到点用给定 prompt 跑一轮完整分析（与用户当时问一句等价，"
                    + "工具全可用），结果落库可查。"
                    + "\n\n**cron 格式**：`分 时 * * 周几`，例如 `0 9 * * 1-5`（工作日 9:00）、"
                    + "`30 15 * * *`（每天 15:30）。"
                    + "\n\n**prompt 必须自包含**：触发时没有当前对话上下文，"
                    + "写「分析 600519 并给出结论与失效条件」而不是「分析一下」。"
                    + "\n\n创建前先跟用户确认：时间、标的、要什么形式的结果。";
            }
            @Override public String whenToUse() {
                return "用户表达「以后每天/每周/固定时间 帮我做某件事」时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "name", Map.of("type", "string", "description", "任务名（用户能看懂，如「茅台晨报」）"),
                    "prompt", Map.of("type", "string", "description", "到点时喂给 agent 的完整指令"),
                    "cron", Map.of("type", "string", "description", "分 时 * * 周几，如 `0 9 * * 1-5`")),
                    "required", List.of("name", "prompt", "cron"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String name = str(args.get("name"));
                String prompt = str(args.get("prompt"));
                String cron = str(args.get("cron"));
                if (name.isBlank() || prompt.isBlank() || cron.isBlank()) {
                    return ToolResult.failed("缺参数：name / prompt / cron 都要给。");
                }
                String created = schedules.create(accountId, name, prompt, cron);
                if (created.startsWith("cron 无法解析") || created.startsWith("创建失败")) {
                    return ToolResult.failed(created);
                }
                return ToolResult.ok(created);
            }
        };
    }

    private Tool listTool(String accountId) {
        return new Tool() {
            @Override public String name() { return "schedule_list"; }
            @Override public String description() {
                return "列出当前账户的所有定时任务（含下次触发时间与上次结果）。";
            }
            @Override public String whenToUse() { return "用户问已有哪些定时任务时"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                var list = schedules.list(accountId);
                return list.isEmpty() ? "还没有任何定时任务。" : String.join("\n", list);
            }
        };
    }

    private Tool cancelTool(String accountId) {
        return new Tool() {
            @Override public String name() { return "schedule_cancel"; }
            @Override public String description() {
                return "取消一条定时任务（按 id）。**不可恢复**，取消前跟用户确认是哪一个。";
            }
            @Override public String whenToUse() { return "用户说「取消那个提醒/别再发了」时"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "id", Map.of("type", "string", "description", "任务 id（从 schedule_list 拿）")),
                    "required", List.of("id"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = str(args.get("id"));
                if (id.isBlank()) return ToolResult.failed("要给 id（先用 schedule_list 查）。");
                if (schedules.cancel(accountId, id)) return ToolResult.ok("已取消 " + id);
                return ToolResult.failed("没有这个任务：" + id);
            }
        };
    }

    private Tool setEnabledTool(String accountId) {
        return new Tool() {
            @Override public String name() { return "schedule_set_enabled"; }
            @Override public String description() {
                return "启用或停用一条定时任务（按 id）：enabled=false 暂停，保留任务与历史，只是不再按 cron 触发；"
                    + "enabled=true 恢复已暂停/自动停用的任务，重置连续失败计数并重新按 cron 排期。"
                    + "\n\n写操作，需要确认；任务不存在、暂停失败或 cron 已无法排期都会明确返回，不假装成功。";
            }
            @Override public String whenToUse() {
                return "用户说「先停一下那个定时任务/暂停提醒」时传 enabled=false；"
                    + "说「恢复那个定时任务/继续提醒」时传 enabled=true";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "id", Map.of("type", "string", "description", "任务 id（从 schedule_list 拿）"),
                    "enabled", Map.of("type", "boolean",
                        "description", "true=恢复并按 cron 重新排期；false=暂停，保留任务与历史")),
                    "required", List.of("id", "enabled"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = str(args.get("id"));
                if (id.isBlank()) return ToolResult.failed("要给 id（先用 schedule_list 查）。");
                Object raw = args.get("enabled");
                if (raw == null) return ToolResult.failed("要给 enabled（true=恢复，false=暂停）。");
                boolean enabled;
                if (raw instanceof Boolean b) {
                    enabled = b;
                } else {
                    String v = String.valueOf(raw).strip().toLowerCase(Locale.ROOT);
                    if (v.equals("true") || v.equals("1") || v.equals("yes")) enabled = true;
                    else if (v.equals("false") || v.equals("0") || v.equals("no")) enabled = false;
                    else return ToolResult.failed("enabled 必须是 true 或 false。");
                }
                if (enabled) {
                    if (schedules.resume(accountId, id)) {
                        return ToolResult.ok("已恢复 " + id + "，已重新按 cron 排期。");
                    }
                    return ToolResult.failed("任务不存在或 cron 无法排期，未恢复：" + id
                        + "（可先用 schedule_list 确认，或取消后重建）。");
                }
                if (schedules.pause(accountId, id)) {
                    return ToolResult.ok("已暂停 " + id + "（不再按 cron 触发，任务与历史保留；"
                        + "用 schedule_set_enabled(enabled=true) 恢复）");
                }
                return ToolResult.failed("没有这个任务或暂停失败：" + id + "（用 schedule_list 确认）。");
            }
        };
    }

    private Tool runTool(String accountId) {
        return new Tool() {
            @Override public String name() { return "schedule_run"; }
            @Override public String description() {
                return "手动运行一次已有定时任务（异步）：提交后立即返回，结果写入任务运行历史，"
                    + "不改变 cron 的下次触发时间。"
                    + "\n\n任务正在手动运行时会被拒绝（不会并发跑两份）；"
                    + "不知道任务 id 先用 schedule_list。";
            }
            @Override public String whenToUse() {
                return "用户说「现在就跑一次/立刻执行这个定时任务」时；不要拿它代替 schedule_create";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "id", Map.of("type", "string", "description", "任务 id（从 schedule_list 拿）")),
                    "required", List.of("id"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public com.jujin.agent.runtime.core.CostTier costTier() {
                return com.jujin.agent.runtime.core.CostTier.HEAVY;
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = str(args.get("id"));
                if (id.isBlank()) return ToolResult.failed("要给 id（先用 schedule_list 查）。");
                Schedules.RunResult result;
                try {
                    result = schedules.run(accountId, id);
                } catch (RuntimeException e) {
                    return ToolResult.failed("手动运行失败："
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
                if (result == null) return ToolResult.failed("调度实现没有返回结果。");
                return result.accepted() ? ToolResult.ok(result.message())
                    : ToolResult.failed(result.message());
            }
        };
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).strip(); }
}
