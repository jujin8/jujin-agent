package com.jujin.agent.local.ability;

import com.jujin.agent.command.CommandAuditStore;
import com.jujin.agent.llm.LlmUsageTracker;
import com.jujin.agent.market.client.ChannelPolicies;
import com.jujin.agent.market.client.HttpExecutor;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 本地运维观测 —— 渠道压力、模型用量、命令审计。
 *
 * <p>这三个 `/命令` 原来只能靠 TUI/Web 面板看；工具化后可以用自然语言问
 * “哪个渠道被限流了”“缓存命中率怎么样”“刚才那条命令执行了什么”。
 *
 * <p>全部只读，且只在本机 local-app 装配：渠道计数、LLM 用量和命令审计都是
 * 进程/本地账户的运行时事实，云端由运维平台负责，不应混进 cloud 工具面。
 */
public final class LocalMetricsAbility implements Ability {

    record ChannelSnapshot(Map<String, ChannelPolicies.Policy> policies,
                           List<HttpExecutor.HostStats> observed) { }

    @FunctionalInterface
    interface ChannelSource {
        ChannelSnapshot snapshot();
    }

    @FunctionalInterface
    interface UsageSource {
        LlmUsageTracker.Snapshot snapshot();
    }

    record AuditPage(long total, List<CommandAuditStore.Entry> rows) { }

    interface AuditSource {
        AuditPage page(String accountId, String origin, String command, String status,
                       int limit, int offset);
    }

    private static final Set<String> ORIGINS = Set.of("WEB", "TUI", "AGENT");
    private static final Set<String> STATUSES = Set.of(
        "RUNNING", "OK", "PARTIAL", "FAILED", "NEEDS_APPROVAL", "DENIED");

    private final ChannelSource channels;
    private final UsageSource usage;
    private final AuditSource audits;

    @Inject
    public LocalMetricsAbility(CommandAuditStore audit) {
        this(
            () -> new ChannelSnapshot(ChannelPolicies.all(), HttpExecutor.stats()),
            LlmUsageTracker::snapshot,
            (accountId, origin, command, status, limit, offset) -> new AuditPage(
                audit.count(accountId, origin, command, status),
                audit.recent(accountId, limit, offset, origin, command, status)));
    }

    LocalMetricsAbility(ChannelSource channels, UsageSource usage, AuditSource audits) {
        this.channels = channels;
        this.usage = usage;
        this.audits = audits;
    }

    @Override public String id() { return "local_metrics"; }
    @Override public String name() { return "本地运行观测"; }
    @Override public String description() {
        return "查看本机运行时观测：数据渠道限流/压力、LLM 用量与缓存命中、命令审计。"
            + "\n\n全部只读；数据来自本进程计数与当前账户审计表。";
    }
    @Override public String whenToUse() {
        return "用户问「哪个数据源被限流/429/403」「模型缓存命中怎么样/花了多少 token」"
            + "「刚才那条命令执行结果/谁触发的」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(channelTool(), usageTool(), auditTool(ctx));
    }

    private Tool channelTool() {
        return new Tool() {
            @Override public String name() { return "get_channel_pressure"; }
            @Override public String description() {
                return "查看数据渠道的限流规则与实际压力（只读）：每个 host 的 req/s 规则、"
                    + "请求数、429/403、错误数与平均耗时。403 可能意味着已被风控，不是普通限流。";
            }
            @Override public String whenToUse() {
                return "用户问数据采集上游为什么慢/被限流/出现 429/403、哪个渠道压力大时；"
                    + "模型慢用 get_model_usage，诊断节点慢用 get_diagnosis_timing。";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                try {
                    return ToolResult.ok(formatChannels(channels.snapshot()));
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取渠道压力失败：" + message(e));
                }
            }
        };
    }

    private Tool usageTool() {
        return new Tool() {
            @Override public String name() { return "get_model_usage"; }
            @Override public String description() {
                return "查看本进程的 LLM 用量与缓存命中（只读）：请求数、prompt/completion token、"
                    + "前缀缓存命中率、首 token 延迟、按模型/按节点用量。"
                    + "\n\ncacheHitRate=-1 表示 provider 未上报缓存字段（不是 0 命中）。";
            }
            @Override public String whenToUse() {
                return "用户问「模型缓存命中怎么样」「花了多少 token/调用了几次」「为什么慢」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                try {
                    return ToolResult.ok(formatUsage(usage.snapshot()));
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取模型用量失败：" + message(e));
                }
            }
        };
    }

    private Tool auditTool(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "get_command_audit"; }
            @Override public String description() {
                return "查询当前账户的命令审计记录（只读）：命令、来源（WEB/TUI/AGENT）、"
                    + "状态、消息、时间和幂等键。用于回答“刚才那条命令执行了什么/谁触发的”。";
            }
            @Override public String whenToUse() {
                return "用户问命令执行历史、审计、来源或某条命令是否成功时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "origin", Map.of("type", "string", "enum", List.of("WEB", "TUI", "AGENT"),
                        "description", "按来源过滤（可选）"),
                    "status", Map.of("type", "string",
                        "enum", List.of("RUNNING", "OK", "PARTIAL", "FAILED",
                            "NEEDS_APPROVAL", "DENIED"),
                        "description", "按状态过滤（可选）"),
                    "command", Map.of("type", "string",
                        "description", "按命令 id 过滤（可选，如 ledger_backfill）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回几条（默认 20，最大 50）"),
                    "offset", Map.of("type", "integer",
                        "description", "跳过几条（默认 0）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                String origin = str(args.get("origin")).strip().toUpperCase(Locale.ROOT);
                if (!origin.isBlank() && !ORIGINS.contains(origin)) {
                    return ToolResult.failed("origin 只能是 WEB / TUI / AGENT。");
                }
                String status = str(args.get("status")).strip().toUpperCase(Locale.ROOT);
                if (!status.isBlank() && !STATUSES.contains(status)) {
                    return ToolResult.failed("status 只能是 RUNNING/OK/PARTIAL/FAILED/"
                        + "NEEDS_APPROVAL/DENIED。");
                }
                String command = str(args.get("command")).strip();
                int limit = intArg(args.get("limit"), 20, 1, 50);
                int offset = intArg(args.get("offset"), 0, 0, 1_000_000);
                try {
                    return ToolResult.ok(formatAudit(audits.page(ctx.accountId(),
                        origin.isBlank() ? null : origin,
                        command.isBlank() ? null : command,
                        status.isBlank() ? null : status, limit, offset), limit, offset));
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取命令审计失败：" + message(e));
                }
            }
        };
    }

    static String formatChannels(ChannelSnapshot snapshot) {
        if (snapshot == null) return "渠道压力：没有可用的观测数据。";
        var observed = snapshot.observed() == null ? List.<HttpExecutor.HostStats>of()
            : snapshot.observed();
        var sb = new StringBuilder("数据渠道压力（本进程观测）\n");
        int rules = snapshot.policies() == null ? 0 : snapshot.policies().size();
        long blocked = observed.stream().filter(s -> s.status403() > 0).count();
        long unregistered = observed.stream().filter(s -> s.ratePerSecond() < 0).count();
        sb.append("规则 host ").append(rules).append(" 个 · 已观测 host ").append(observed.size())
            .append(" 个 · 403 host ").append(blocked)
            .append(" 个 · 未注册 host ").append(unregistered).append(" 个\n");
        if (observed.isEmpty()) {
            sb.append("还没有渠道请求记录（进程刚启动，或尚未访问上游）。");
            return sb.toString();
        }
        sb.append("压力最大的渠道（按请求数）：\n");
        int shown = 0;
        for (var s : observed) {
            if (shown++ >= 12) break;
            sb.append("  - ").append(s.host()).append(" · ")
                .append(s.ratePerSecond() < 0 ? "未配规则(默认)" : s.ratePerSecond() + "/s")
                .append(" · 请求 ").append(s.requests())
                .append(" · 429 ").append(s.status429())
                .append(" · 403 ").append(s.status403())
                .append(" · 错误 ").append(s.errors())
                .append(" · 平均 ").append(Math.round(s.avgMillis())).append("ms\n");
        }
        if (observed.size() > 12) sb.append("  … 其余 ").append(observed.size() - 12).append(" 个略。\n");
        sb.append("提示：429 是限流；403 可能已被上游风控。未配规则的 host 使用默认限流，最容易被忽略。");
        return sb.toString();
    }

    static String formatUsage(LlmUsageTracker.Snapshot s) {
        if (s == null) return "模型用量：没有可用的统计。";
        var sb = new StringBuilder("模型用量（本进程累计）\n");
        if (s.requests() == 0) {
            sb.append("还没有 LLM 调用记录。");
            return sb.toString();
        }
        sb.append("请求 ").append(s.requests())
            .append(" · prompt ").append(s.promptTokens())
            .append(" · completion ").append(s.completionTokens())
            .append(" · 缓存创建 ").append(s.cacheCreationTokens()).append('\n');
        sb.append("缓存命中：").append(rate(s.cacheHitRate()))
            .append(" · 首 token 平均：").append(ms(s.avgFirstTokenMs()))
            .append("（样本 ").append(s.firstTokenSamples()).append("）\n");
        if (!s.byModel().isEmpty()) {
            sb.append("按模型：\n");
            int i = 0;
            for (var e : s.byModel().entrySet()) {
                if (i++ >= 8) break;
                sb.append("  - ").append(e.getKey()).append("：").append(e.getValue()).append(" 次\n");
            }
        }
        if (!s.byRole().isEmpty()) {
            sb.append("按节点（请求/缓存命中）：\n");
            int i = 0;
            for (var e : s.byRole().entrySet()) {
                if (i++ >= 8) break;
                var u = e.getValue();
                long total = u.cacheHit() + u.cacheMiss();
                sb.append("  - ").append(e.getKey()).append("：").append(u.requests())
                    .append(" 次 · ").append(total <= 0 ? "缓存未上报"
                        : rate((double) u.cacheHit() / total)).append('\n');
            }
        }
        sb.append("说明：cacheHitRate=-1 表示 provider 未上报缓存字段；首 token 只统计流式请求。");
        return sb.toString();
    }

    static String formatAudit(AuditPage page, int limit, int offset) {
        if (page == null) return "命令审计：没有可用的数据。";
        if (page.rows().isEmpty()) {
            return "命令审计：没有匹配的记录（total=" + page.total() + "）。";
        }
        var sb = new StringBuilder("命令审计（total ").append(page.total())
            .append(" · offset ").append(offset).append(" · 本页 ").append(page.rows().size())
            .append("）\n");
        for (var r : page.rows()) {
            sb.append("  - ").append(r.createdAt()).append(" · ")
                .append(r.origin()).append(" · ").append(r.commandId())
                .append(" · ").append(r.status());
            String message = truncate(r.message(), 120);
            if (!message.isBlank()) sb.append(" · ").append(message);
            sb.append('\n');
        }
        long next = (long) Math.max(0, offset) + page.rows().size();
        if (next < page.total()) {
            sb.append("还有 ").append(page.total() - next).append(" 条；用 offset=")
                .append(next).append(" 继续（上限 ").append(limit).append("）。");
        } else {
            sb.append("已到末页。");
        }
        return sb.toString();
    }

    private static String rate(double v) {
        return v < 0 ? "未上报" : String.format(Locale.ROOT, "%.1f%%", v * 100);
    }

    private static String ms(double v) {
        return v < 0 ? "无样本" : Math.round(v) + "ms";
    }

    private static int intArg(Object value, int fallback, int min, int max) {
        int v = fallback;
        if (value instanceof Number n) v = n.intValue();
        else if (value != null) {
            try { v = Integer.parseInt(String.valueOf(value).strip()); }
            catch (NumberFormatException ignored) { }
        }
        return Math.max(min, Math.min(max, v));
    }

    private static String str(Object value) { return value == null ? "" : String.valueOf(value); }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
