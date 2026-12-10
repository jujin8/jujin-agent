package com.jujin.agent.local.ability;

import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.watch.WatchService;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/**
 * 事件盯盘状态 —— 把 `/watch` 的只读快照交给对话层。
 *
 * <p>为什么放在 local-app：`WatchService` 是本地进程里的复核编排器，cloud 没有
 * 这条后台链路；工具只在本机出现，避免给云端装一个永远空着的“盯盘”入口。
 *
 * <p>事件是**待复核线索**，不是结论。工具只负责把状态说清楚，复核判断仍由
 * watch reviewer / 诊断链完成。
 */
public final class WatchStatusAbility implements Ability {

    /** 测试缝：生产由 {@link WatchService#snapshot(String)} 提供。 */
    @FunctionalInterface
    interface SnapshotSource {
        Map<String, Object> snapshot(String accountId);
    }

    private final SnapshotSource snapshots;

    @Inject
    public WatchStatusAbility(WatchService watch) {
        this(watch::snapshot);
    }

    WatchStatusAbility(SnapshotSource snapshots) {
        this.snapshots = snapshots;
    }

    @Override public String id() { return "watch"; }
    @Override public String name() { return "事件盯盘"; }
    @Override public String description() {
        return "查看事件盯盘状态：待复核事件数、今日复核次数/上限、是否正在复核、最近事件与复核结果。"
            + "\n\n只读，不触发复核、不发网络请求、不改任何状态。"
            + "\n\n事件是**线索不是结论**：需要判断时再结合行情、公告或 deep_diagnosis。";
    }
    @Override public String whenToUse() {
        return "用户问「盯盘有什么情况」「有没有需要我处理的」「今天有哪些异动」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(statusTool(ctx));
    }

    private Tool statusTool(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "get_watch_status"; }
            @Override public String description() {
                return "读取当前账户的事件盯盘状态（只读）：待复核、复核中、今日复核/上限、"
                    + "最近事件和最近复核结果。事件本身是待复核线索，不是投资结论。";
            }
            @Override public String whenToUse() {
                return "用户问「盯盘有什么情况」「今天有没有待复核/待处理」时；"
                    + "这是盯盘复核队列，不是新闻/公告检索；事件结论不要由它推断。";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                Map<String, Object> snapshot;
                try {
                    snapshot = snapshots.snapshot(ctx.accountId());
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取盯盘状态失败："
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
                if (snapshot == null) return ToolResult.failed("盯盘状态不可用（服务未装配）。");
                return ToolResult.ok(format(ctx.accountId(), snapshot));
            }
        };
    }

    static String format(String accountId, Map<String, Object> s) {
        var events = rows(s.get("events"));
        var reviews = rows(s.get("reviews"));
        var sb = new StringBuilder("事件盯盘（账户 ").append(accountId).append("）\n");
        sb.append("待复核 ").append(num(s.get("pending")))
            .append(" · 复核中 ").append(yesNoText(s.get("running")))
            .append(" · 今日复核 ").append(num(s.get("reviewsToday")))
            .append("/").append(num(s.get("maxReviewsPerDay")));
        String last = str(s.get("lastReviewAt"));
        sb.append(last.isBlank() ? " · 上次复核：无" : " · 上次复核：" + last).append('\n');

        sb.append("最近事件：\n");
        if (events.isEmpty()) {
            sb.append("  暂无。\n");
        } else {
            int from = Math.max(0, events.size() - 8);
            for (int i = from; i < events.size(); i++) {
                var e = events.get(i);
                sb.append("  - ").append(str(e.get("observedAt")))
                    .append(" · ").append(str(e.get("kind")));
                String code = str(e.get("code"));
                String name = str(e.get("name"));
                if (!code.isBlank() || !name.isBlank()) {
                    sb.append(" · ").append(code);
                    if (!name.isBlank()) sb.append(' ').append(name);
                }
                String source = str(e.get("source"));
                if (!source.isBlank()) sb.append("（").append(source).append("）");
                String summary = truncate(str(e.get("summary")), 160);
                if (!summary.isBlank()) sb.append("：").append(summary);
                sb.append('\n');
            }
            if (events.size() > 8) sb.append("  … 其余 ").append(events.size() - 8).append(" 条请在 Web /watch 查看。\n");
        }

        sb.append("最近复核：\n");
        if (reviews.isEmpty()) {
            sb.append("  暂无。\n");
        } else {
            int from = Math.max(0, reviews.size() - 3);
            for (int i = from; i < reviews.size(); i++) {
                var r = reviews.get(i);
                boolean ok = Boolean.TRUE.equals(r.get("ok"));
                sb.append("  - ").append(str(r.get("reviewedAt")))
                    .append(" · ").append(ok ? "成功" : "失败");
                String text = truncate(ok ? str(r.get("text")) : str(r.get("error")), 160);
                if (!text.isBlank()) sb.append("：").append(text);
                sb.append('\n');
            }
        }
        sb.append("注意：事件是待复核线索，不是结论；需要判断时结合行情、公告或 deep_diagnosis。");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance)
            .map(v -> (Map<String, Object>) v).toList();
    }

    private static int num(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static String yesNoText(Object value) {
        return Boolean.TRUE.equals(value) ? "是" : "否";
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
