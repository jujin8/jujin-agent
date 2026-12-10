package com.jujin.agent.local.ability;

import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本地市场数据回填 —— 把 `/data-backfill` 的状态与启停交给对话层。
 *
 * <p>为什么要拆成只读/写入两个工具：`get_data_backfill` 是查进度，不能因为同一个
 * 工具里还有 start 就被审批拦住；`control_data_backfill` 会写本地库并触发大量网络
 * 采集，必须按 WRITE 走确认。两个工具共用一个 ability，但不共用 sensitivity。
 *
 * <p>只在本机 local-app 装配；cloud 没有这条窗口回填链路。
 */
public final class DataBackfillAbility implements Ability {

    private static final List<String> DEFAULT_PHASES =
        List.of("kline_daily", "periods", "adjfactor");

    /** 测试缝 + 生产服务的窄接口。 */
    interface BackfillControl {
        Map<String, Object> status();

        Map<String, Object> start(Set<String> phases, List<String> codes,
                                  LocalDate since, boolean restart);

        void stop();
    }

    private final BackfillControl control;

    /** 生产装配用：延迟取服务，避免在容器贡献阶段构造沉重的回填服务。 */
    public DataBackfillAbility(java.util.function.Supplier<DataBackfillService> service) {
        this(new ServiceControl(service));
    }

    DataBackfillAbility(BackfillControl control) {
        this.control = control;
    }

    @Override public String id() { return "data_backfill"; }
    @Override public String name() { return "本地数据回填"; }
    @Override public String description() {
        return "查看并控制本地市场数据的窗口回填（K 线/周期/复权因子）。"
            + "\n\n- get_data_backfill：只读进度（状态、百分比、当前窗口、阶段）。"
            + "\n- control_data_backfill：start/stop，写本地库并触发大量网络采集，"
            + "会持续数十分钟；必须由用户明确要求，单只票补数据请用 refresh_data。";
    }
    @Override public String whenToUse() {
        return "用户问「数据补到哪了/还在回填吗」用 get_data_backfill；"
            + "明确要求开始或暂停后台回填才用 control_data_backfill";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(statusTool(), controlTool());
    }

    private Tool statusTool() {
        return new Tool() {
            @Override public String name() { return "get_data_backfill"; }
            @Override public String description() {
                return "查看本地市场数据窗口回填的进度（只读）：状态、百分比、当前窗口、"
                    + "K 线/周期/复权因子各阶段进度。不启动、不暂停任何任务。";
            }
            @Override public String whenToUse() {
                return "查看历史窗口回填（K 线/周期/复权因子）的进度、是否在跑、为什么还没补齐时；"
                    + "每日采集/刷新用 data_status(view=refresh)，事件回填用 event_coverage。";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                try {
                    return ToolResult.ok(formatStatus(control.status()));
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取数据回填进度失败：" + message(e));
                }
            }
        };
    }

    private Tool controlTool() {
        return new Tool() {
            @Override public String name() { return "control_data_backfill"; }
            @Override public String description() {
                return "启动或暂停本地市场数据的窗口回填。"
                    + "\n\nstart 会写本地库并触发全市场网络采集，通常持续数十分钟；"
                    + "stop 只是请求当前窗口尽快停下，已写入的数据不回滚。"
                    + "\n\n只读进度用 get_data_backfill；单只票补行情用 refresh_data，不要用本工具。";
            }
            @Override public String whenToUse() {
                return "用户明确说「把历史数据补一下/开始回填/暂停回填」时；不要自行猜测启动";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "action", Map.of("type", "string", "enum", List.of("start", "stop"),
                        "description", "start=启动/续跑，stop=请求暂停"),
                    "phases", Map.of("type", "string",
                        "description", "可选阶段，逗号分隔；默认 kline_daily,periods,adjfactor"),
                    "codes", Map.of("type", "string",
                        "description", "可选股票代码，逗号分隔；默认全部 CN 股票"),
                    "since", Map.of("type", "string",
                        "description", "可选起始日 YYYY-MM-DD；已有足够覆盖时可能跳过"),
                    "restart", Map.of("type", "boolean",
                        "description", "是否重跑已完成窗口（默认 false，代价高）")),
                    "required", List.of("action"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                String action = str(args.get("action")).toLowerCase(java.util.Locale.ROOT);
                if ("start".equals(action)) return start(args);
                if ("stop".equals(action)) return stop();
                return ToolResult.failed("action 只能是 start 或 stop；查进度请用 get_data_backfill。");
            }

            private ToolResult start(Map<String, Object> args) {
                var before = control.status();
                if (running(before)) {
                    return ToolResult.ok("数据回填已在运行，未重复启动。\n" + formatStatus(before));
                }
                Set<String> phases;
                List<String> codes;
                LocalDate since;
                boolean restart;
                try {
                    phases = phases(args.get("phases"));
                    codes = codes(args.get("codes"));
                    since = since(args.get("since"));
                    restart = Boolean.TRUE.equals(args.get("restart"));
                } catch (IllegalArgumentException e) {
                    return ToolResult.failed(e.getMessage());
                }
                try {
                    var after = control.start(phases, codes, since, restart);
                    return ToolResult.ok("已启动数据回填。\n" + formatStatus(after));
                } catch (RuntimeException e) {
                    return ToolResult.failed("启动数据回填失败：" + message(e));
                }
            }

            private ToolResult stop() {
                var before = control.status();
                if (!running(before)) {
                    return ToolResult.ok("当前没有运行中的数据回填。\n" + formatStatus(before));
                }
                try {
                    control.stop();
                    return ToolResult.ok("已请求暂停数据回填；当前窗口会尽快停下，已写入的数据不回滚。\n"
                        + formatStatus(control.status()));
                } catch (RuntimeException e) {
                    return ToolResult.failed("暂停数据回填失败：" + message(e));
                }
            }
        };
    }

    static String formatStatus(Map<String, Object> s) {
        if (s == null || s.isEmpty()) return "数据回填：状态不可用。";
        String status = str(s.get("status"));
        boolean running = running(s);
        int percent = num(s.get("percent"));
        var sb = new StringBuilder("数据回填：")
            .append(statusLabel(status, running)).append(" · ").append(percent).append('%');
        String window = currentWindow(s);
        if (!window.isBlank()) sb.append(" · 当前窗口 ").append(window);
        String updated = str(s.get("updatedAt"));
        if (!updated.isBlank()) sb.append(" · 更新于 ").append(updated);
        sb.append('\n');

        var phases = map(s.get("phases"));
        if (!phases.isEmpty()) {
            sb.append("阶段：");
            int i = 0;
            for (var e : phases.entrySet()) {
                if (i++ > 0) sb.append(" · ");
                var p = map(e.getValue());
                sb.append(e.getKey()).append(' ').append(num(p.get("completed")))
                    .append('/').append(num(p.get("total")))
                    .append(" (").append(str(p.get("status"))).append(')');
                if (i >= 6) {
                    if (phases.size() > i) sb.append(" · …");
                    break;
                }
            }
            sb.append('\n');
        }
        return sb.append("（回填期间可以继续对话；单只股票补数据用 refresh_data）").toString();
    }

    private static boolean running(Map<String, Object> s) {
        return Boolean.TRUE.equals(s.get("running")) || "running".equals(str(s.get("status")));
    }

    private static String statusLabel(String status, boolean running) {
        return switch (status == null ? "" : status) {
            case "running" -> "运行中";
            case "paused" -> "已暂停";
            case "completed" -> "已完成";
            case "failed" -> "失败";
            case "cancelled" -> "已停止";
            case "idle" -> "尚未开始";
            default -> running ? "运行中" : (status.isBlank() ? "未知" : status);
        };
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance)
            .map(v -> (Map<String, Object>) v).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String currentWindow(Map<String, Object> s) {
        for (var w : rows(s.get("klineWindows"))) {
            if ("running".equals(str(w.get("status")))) return window(w);
        }
        for (var w : rows(s.get("klineWindows"))) {
            if (!"done".equals(str(w.get("status")))) return window(w);
        }
        return "";
    }

    private static String window(Map<String, Object> w) {
        String start = str(w.get("start"));
        String end = str(w.get("end"));
        return start.isBlank() && end.isBlank() ? "" : start + " → " + end;
    }

    private static Set<String> phases(Object raw) {
        String value = str(raw).strip();
        var out = new LinkedHashSet<String>();
        if (value.isBlank()) {
            out.addAll(DEFAULT_PHASES);
            return out;
        }
        for (String p : value.split(",")) {
            if (!p.isBlank()) out.add(p.strip().toLowerCase(java.util.Locale.ROOT));
        }
        if (out.isEmpty()) throw new IllegalArgumentException("phases 不能为空；留空使用默认阶段");
        return out;
    }

    private static List<String> codes(Object raw) {
        String value = str(raw).strip();
        if (value.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String c : value.split(",")) {
            if (!c.isBlank()) out.add(c.strip());
        }
        return out;
    }

    private static LocalDate since(Object raw) {
        String value = str(raw).strip();
        if (value.isBlank()) return null;
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("since 必须是 YYYY-MM-DD：" + value);
        }
    }

    private static int num(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    /** 生产适配：DataBackfillService 的进度 JSON + percent/running。 */
    private static final class ServiceControl implements BackfillControl {
        /** 延迟到工具调用时再构造：回填服务依赖完整 SourceAdapter 扩展，容器构造期不可用。 */
        private final java.util.function.Supplier<DataBackfillService> service;

        ServiceControl(java.util.function.Supplier<DataBackfillService> service) {
            this.service = service;
        }

        private DataBackfillService get() {
            return service.get();
        }

        @Override public Map<String, Object> status() {
            var s = get();
            var p = s.loadProgress();
            var m = new LinkedHashMap<>(p.toJson());
            m.put("percent", p.percent());
            m.put("running", s.isRunning());
            return m;
        }

        @Override public Map<String, Object> start(Set<String> phases, List<String> codes,
                                                   LocalDate since, boolean restart) {
            var s = get();
            var p = s.start(phases, codes, since, restart);
            var m = new LinkedHashMap<>(p.toJson());
            m.put("percent", p.percent());
            m.put("running", s.isRunning());
            return m;
        }

        @Override public void stop() {
            get().cancel();
        }
    }
}
