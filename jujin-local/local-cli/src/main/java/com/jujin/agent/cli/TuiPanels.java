package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * **抽屉面板的渲染**（纯函数：JSON 文本 → 要打印的行）。
 *
 * <h2>为什么必须结构化</h2>
 * 抽屉原本直接 `println(json)`。用户看不懂，也没法比较 —— 面版的存在意义是
 * "一眼看出哪条任务该管、哪个渠道被打狠了"。所以这里把 JSON 变成**定宽表格**。
 *
 * <p>抽成纯函数同样是为了可测：面板里的时间格式、状态词、空数据提示都是有判断的逻辑。
 */
public final class TuiPanels {

    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(java.time.ZoneId.of("Asia/Shanghai"));

    private TuiPanels() {}

    /** `/sched`：定时任务表。 */
    public static List<String> schedules(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/schedules 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root.getArray("schedules");
            if (arr == null || arr.size() == 0) {
                return List.of("（还没有定时任务 —— 在对话里说「每天早上 9 点给我一份简报」即可创建）");
            }
            var out = new ArrayList<String>();
            out.add(String.format("%-18s %-12s %-14s %-13s %-8s %s",
                "名称", "id", "cron", "下次触发", "上次", "结果"));
            for (int i = 0; i < arr.size(); i++) {
                var s = arr.getObject(i);
                String name = cut(str(s, "name"), 18);
                String id = cut(str(s, "id"), 12);
                String cron = cut(str(s, "cron"), 14);
                // 这两个字段是 **ISO 字符串**（不是 epoch 数字）—— 用 num() 会静默取到 0，
                // 面板就显示成"未排期"，而任务其实排得好好的（实测踩到）
                Instant next = instant(s, "nextFireAt");
                Instant last = instant(s, "lastFiredAt");
                String status = str(s, "lastStatus");
                if (status == null || status.isBlank()) status = "从未运行";
                if ("skipped".equals(status)) status = "跳过";
                if ("ok".equals(status)) status = "成功";
                if ("failed".equals(status)) status = "失败";
                String err = str(s, "lastError");
                String state = bool(s, "paused")
                    ? (bool(s, "autoDisabled") ? " ［自动停用］" : " ［已暂停］") : "";
                out.add(String.format("%-18s %-12s %-14s %-13s %-8s %s%s",
                    name + state, id, cron, next != null ? TIME.format(next) : "未排期",
                    last != null ? TIME.format(last) : "—",
                    status, err == null || err.isBlank() ? "" : " · " + cut(err, 30)));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/sessions`：会话列表；`*` 标记当前会话，归档/队列/等待态都要看得出来。 */
    public static List<String> sessions(String json, String current) {
        if (json == null || json.isBlank()) return List.of("（/api/sessions 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root.getArray("sessions");
            if (arr == null || arr.isEmpty()) {
                if (current != null && !current.isBlank()) {
                    return List.of("会话（* = 当前）：", "* " + cut(current, 26)
                        + "  （新会话，尚未落盘）");
                }
                return List.of("（还没有会话）");
            }
            var out = new ArrayList<String>();
            out.add("会话（* = 当前）：");
            boolean currentSeen = false;
            for (int i = 0; i < arr.size(); i++) {
                var s = arr.getObject(i);
                String id = str(s, "id");
                if (id == null) id = "";
                boolean isCurrent = id.equals(current);
                if (isCurrent) currentSeen = true;
                Instant updated = instant(s, "updatedAt");
                var flags = new ArrayList<String>();
                if (str(s, "visible") != null && !bool(s, "visible")) flags.add("归档");
                if (bool(s, "live")) flags.add("live");
                if (num(s, "queued") > 0) flags.add("队列 " + num(s, "queued")
                    + (bool(s, "queuePaused") ? "（暂停）" : ""));
                if (s.containsKey("awaitingMs") && num(s, "awaitingMs") >= 0) flags.add("待确认");
                if (bool(s, "stalled")) flags.add("停滞");
                out.add(String.format("%s %-26s %-11s %-8s %s",
                    isCurrent ? "*" : " ", cut(id, 26),
                    updated == null ? "—" : TIME.format(updated),
                    cut(str(s, "turnState"), 8),
                    flags.isEmpty() ? "" : String.join(" · ", flags)));
            }
            if (!currentSeen && current != null && !current.isBlank()) {
                out.add("* " + cut(current, 26) + "  （新会话，尚未落盘）");
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（会话列表解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/run`：长任务状态；只给事实，不把 summary 当完整正文。 */
    public static List<String> run(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/runs/{id} 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            String id = str(r, "runId");
            String title = str(r, "title");
            out.add("run " + (id == null ? "?" : id)
                + (title == null || title.isBlank() ? "" : " · " + title));
            String status = str(r, "status");
            long done = num(r, "stepsDone");
            long elapsed = num(r, "elapsedMs");
            out.add("  状态 " + statusText(status)
                + " · 已完成 " + done + " 步"
                + (elapsed > 0 ? " · " + seconds(elapsed) : ""));
            String step = str(r, "currentStep");
            if (step != null && !step.isBlank()) out.add("  当前步骤 " + cut(oneLine(step), 100));
            String summary = str(r, "summary");
            if (summary != null && !summary.isBlank()) out.add("  摘要 " + cut(oneLine(summary), 180));
            String error = str(r, "error");
            if (error != null && !error.isBlank()) out.add("  错误 " + cut(oneLine(error), 180));
            if (Boolean.TRUE.equals(r.getBoolean("terminal"))) {
                out.add("  （已结束；完整正文用 get_task_result 工具按 offset 分页取）");
            } else {
                out.add("  → /run-cancel " + (id == null ? "<runId>" : id) + " 可取消");
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（run 解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/run-cancel`：成功/已结束/失败都明确说清，不把 409 当异常。 */
    public static List<String> runCancel(String json) {
        if (json == null || json.isBlank()) return List.of("（取消失败：响应为空）");
        try {
            var r = JsonUtils.parseObject(json);
            boolean cancelled = Boolean.TRUE.equals(r.getBoolean("cancelled"));
            String status = statusText(str(r, "status"));
            String message = str(r, "message");
            return List.of((cancelled ? "✓ 已取消" : "! 未取消")
                + " · " + status
                + (message == null || message.isBlank() ? "" : " —— " + cut(message, 120)));
        } catch (RuntimeException e) {
            return List.of("（取消响应解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/watch`：事件盯盘快照。事件是线索，不是结论。 */
    public static List<String> watch(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/watch 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            long pending = num(r, "pending");
            boolean running = Boolean.TRUE.equals(r.getBoolean("running"));
            long today = num(r, "reviewsToday");
            long max = num(r, "maxReviewsPerDay");
            Instant last = instant(r, "lastReviewAt");
            out.add("盯盘 · 待复核 " + pending
                + " · 复核中 " + yesNo(running)
                + " · 今日 " + today + "/" + (max > 0 ? max : "?")
                + (last == null ? "" : " · 上次 " + TIME.format(last)));
            var events = r.getArray("events");
            out.add("最近事件：");
            if (events == null || events.isEmpty()) {
                out.add("  （还没有事件）");
            } else {
                int from = Math.max(0, events.size() - 8);
                for (int i = from; i < events.size(); i++) {
                    var e = events.getObject(i);
                    Instant at = instant(e, "observedAt");
                    String kind = watchKind(str(e, "kind"));
                    String code = str(e, "code");
                    String name = str(e, "name");
                    String label = code == null ? "" : code;
                    if (name != null && !name.isBlank()) label += " " + name;
                    out.add("  " + (at == null ? "—" : TIME.format(at)) + "  "
                        + kind + "  " + cut(label, 24) + "  "
                        + cut(oneLine(str(e, "summary")), 90));
                }
            }
            var reviews = r.getArray("reviews");
            out.add("最近复核：");
            if (reviews == null || reviews.isEmpty()) {
                out.add("  （还没有复核记录）");
            } else {
                int from = Math.max(0, reviews.size() - 5);
                for (int i = from; i < reviews.size(); i++) {
                    var v = reviews.getObject(i);
                    boolean ok = !Boolean.FALSE.equals(v.getBoolean("ok"));
                    Instant at = instant(v, "reviewedAt");
                    String text = str(v, "text");
                    String error = str(v, "error");
                    out.add("  " + (at == null ? "—" : TIME.format(at)) + "  "
                        + (ok ? "✓ " : "✗ ") + cut(oneLine(ok ? text : error), 100));
                }
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（盯盘解析失败：" + e.getMessage() + "）");
        }
    }

    private static String statusText(String status) {
        if (status == null || status.isBlank()) return "?";
        return switch (status) {
            case "QUEUED" -> "排队中";
            case "RUNNING" -> "执行中";
            case "SUCCEEDED" -> "已完成";
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            case "INTERRUPTED" -> "被中断";
            case "SKIPPED" -> "未启动";
            default -> status;
        };
    }

    private static String watchKind(String kind) {
        return switch (kind == null ? "" : kind) {
            case "PRICE" -> "价格";
            case "ANNOUNCEMENT" -> "公告";
            case "EARNINGS" -> "财报";
            case "FUND_FLOW" -> "资金流";
            default -> kind == null || kind.isBlank() ? "盯盘" : kind;
        };
    }

    private static String seconds(long ms) {
        return String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    /** `/sched runs`：定时任务最近运行历史（结果只给一行摘要）。 */
    public static List<String> scheduleRuns(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/schedules/{id}/runs 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            String sid = str(r, "scheduleId");
            out.add("定时任务运行历史" + (sid == null || sid.isBlank() ? "" : " · " + sid));
            var runs = r.getArray("runs");
            if (runs == null || runs.isEmpty()) {
                out.add("  （还没有运行记录）");
                return out;
            }
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.getObject(i);
                Instant at = instant(run, "firedAt");
                boolean ok = Boolean.TRUE.equals(run.getBoolean("ok"));
                String result = str(run, "result");
                String error = str(run, "error");
                out.add("  " + (at == null ? "—" : TIME.format(at)) + "  "
                    + (ok ? "✓ " : "✗ ")
                    + cut(oneLine(ok ? result : error), 110));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（运行历史解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/status`：会话只读状态快照（running/审批/问题/队列/插话/接收）。 */
    public static List<String> sessionStatus(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/sessions/{id}/status 不可用）");
        try {
            var s = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            out.add("会话 " + str(s, "sessionId"));
            out.add("  状态 " + orUnknown(str(s, "turnState"))
                + " · live " + yesNo(bool(s, "live"))
                + " · 运行 " + yesNo(bool(s, "running")));
            out.add("  待审批 " + yesNo(bool(s, "awaitingApproval"))
                + " · 待答问题 " + num(s, "questionCount"));
            out.add("  队列 " + num(s, "queued")
                + " · 执行中 " + num(s, "inflight")
                + " · 插话 " + num(s, "steerPending")
                + " · 暂停 " + yesNo(bool(s, "queuePaused"))
                + " · 满 " + yesNo(bool(s, "queueFull")));
            out.add("  可接收 " + yesNo(bool(s, "canAccept"))
                + "（" + orUnknown(str(s, "admission")) + "）");
            if (bool(s, "awaitingApproval")) out.add("  → /approvals 查看并直接决策");
            if (num(s, "questionCount") > 0) out.add("  → /questions 查看并回答");
            if (num(s, "queued") > 0) out.add("  → /continue 恢复并订阅");
            if (bool(s, "running") || bool(s, "awaitingApproval")) {
                out.add("  → /stop 停止当前轮");
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/approvals`：待审批批次的只读视图。 */
    public static List<String> approvals(String json, String session) {
        if (json == null || json.isBlank()) return List.of("（待审批接口不可用或会话不存在）");
        try {
            var root = JsonUtils.parseObject(json);
            if (!Boolean.TRUE.equals(root.getBoolean("pending"))) {
                return List.of("✓ 当前没有待审批");
            }
            var a = root.getObject("approval");
            if (a == null) return List.of("⚠ 服务端说有待审批，但没有返回 approval 对象");
            var out = new ArrayList<String>();
            String id = str(a, "approvalId");
            String status = str(a, "status");
            out.add("待审批批次 " + (id == null ? "?" : id)
                + (session == null || session.isBlank() ? "" : " · 会话 " + session)
                + (status == null || status.isBlank() ? "" : " · " + status));
            var calls = a.getArray("calls");
            var decisions = a.getObject("decisions");
            if (calls == null || calls.isEmpty()) {
                out.add("  （没有工具调用明细）");
            } else {
                for (int i = 0; i < calls.size(); i++) {
                    var c = calls.getObject(i);
                    if (c == null) continue;
                    String decision = str(c, "decision");
                    String tool = str(c, "tool");
                    String callId = str(c, "callId");
                    String state = decision == null ? "?" : decision;
                    if (decisions != null && callId != null && decisions.containsKey(callId)) {
                        state = Boolean.TRUE.equals(decisions.getBoolean(callId))
                            ? "已允许" : "已拒绝";
                    }
                    out.add("  " + state + "  " + cut(tool, 28) + "  " + cut(callId, 32));
                }
            }
            String assistant = str(a, "assistantText");
            if (assistant != null && !assistant.isBlank()) {
                out.add("  " + cut(assistant, 100));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（待审批解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/questions`：待答问题的只读视图。 */
    public static List<String> questions(String json, String session) {
        if (json == null || json.isBlank()) return List.of("（问题接口不可用或会话不存在）");
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root.getArray("questions");
            if (arr == null || arr.isEmpty()) return List.of("✓ 当前没有待答问题");
            var out = new ArrayList<String>();
            out.add("待答问题 · 会话 " + (session == null ? "?" : session));
            for (int i = 0; i < arr.size(); i++) {
                var q = arr.getObject(i);
                if (q == null) continue;
                String id = str(q, "questionId");
                String text = str(q, "text");
                String status = str(q, "status");
                out.add("  " + cut(id, 28) + "  [" + (status == null ? "?" : status)
                    + "]  " + cut(text, 80));
                var options = q.getArray("options");
                if (options != null && !options.isEmpty()) {
                    var opts = new ArrayList<String>();
                    for (int j = 0; j < options.size(); j++) {
                        String o = options.getString(j);
                        if (o != null && !o.isBlank()) opts.add((j + 1) + ") " + cut(o, 32));
                    }
                    if (!opts.isEmpty()) out.add("      选项：" + String.join("  ", opts));
                }
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（待答问题解析失败：" + e.getMessage() + "）");
        }
    }

    /**
     * `/history`：按 turnId 分组的对话历史，并标出当前回退点。
     *
     * <p>服务端只返回可见投影（已回退的消息本来就不会出现），所以这里不重新判断
     * turn 是否被隐藏；只把 `rewoundThroughTurnId` 画在对应 turn 上。turnId 必须完整显示，
     * 用户要拿它执行 `/rewind`，截断会让命令永远失败。
     */
    public static List<String> history(String json, String session) {
        if (json == null || json.isBlank()) return List.of("（/api/chat/history 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var sessions = root.getArray("sessions");
            if (sessions == null || sessions.isEmpty()) return List.of("（还没有会话）");
            com.jujin.freeway.commons.json.JsonObject found = null;
            for (int i = 0; i < sessions.size(); i++) {
                var s = sessions.getObject(i);
                if (s != null && (session == null || session.isBlank()
                    || session.equals(str(s, "sessionId")))) {
                    found = s;
                    break;
                }
            }
            if (found == null) {
                return List.of("（会话 " + session + " 没有历史；先发一条消息，或 /sessions 确认 id）");
            }
            var out = new ArrayList<String>();
            String sid = str(found, "sessionId");
            String state = str(found, "turnState");
            Instant updated = instant(found, "updatedAt");
            out.add("历史 · 会话 " + (sid == null ? "?" : sid));
            out.add("  状态 " + orUnknown(state)
                + (updated == null ? "" : " · 更新 " + TIME.format(updated))
                + (bool(found, "visible") ? "" : " · 已归档"));
            long total = num(found, "messageCount");
            var messages = found.getArray("messages");
            int shown = messages == null ? 0 : messages.size();
            if (total > shown) {
                out.add("  消息 " + total + " 条 · 仅显示最近 " + shown + " 条");
            }

            String rewindTurn = str(found, "rewoundThroughTurnId");
            var rewind = found.getObject("rewind");
            if ((rewindTurn == null || rewindTurn.isBlank()) && rewind != null) {
                rewindTurn = str(rewind, "throughTurnId");
            }
            String lastTurn = null;
            if (messages != null) {
                for (int i = 0; i < messages.size(); i++) {
                    var m = messages.getObject(i);
                    if (m == null) continue;
                    String turnId = str(m, "turnId");
                    if (turnId == null || turnId.isBlank()) turnId = "";
                    if (lastTurn == null || !lastTurn.equals(turnId)) {
                        lastTurn = turnId;
                        String line = "  turn " + (turnId.isBlank() ? "（无 turnId，不可回退）" : turnId);
                        if (!turnId.isBlank() && turnId.equals(rewindTurn)) line += "  ↩ 回退点";
                        out.add(line);
                    }
                    String role = str(m, "role");
                    String who = switch (role == null ? "" : role) {
                        case "user" -> "你";
                        case "assistant" -> "助手";
                        case "tool" -> "工具";
                        case "system" -> "系统";
                        default -> role == null || role.isBlank() ? "?" : role;
                    };
                    out.add("    " + who + "  " + cut(str(m, "content"), 100));
                }
            }
            if (messages == null || messages.isEmpty()) out.add("  （没有可见消息）");

            if (rewindTurn != null && !rewindTurn.isBlank()) {
                long hiddenTurns = num(found, "hiddenTurns");
                long hiddenMessages = num(found, "hiddenMessageCount");
                Instant at = instant(found, "rewoundAt");
                out.add("↩ 最近回退点 " + rewindTurn
                    + " · 隐藏 " + hiddenTurns + " 轮 / " + hiddenMessages + " 条"
                    + (at == null ? "" : " · " + TIME.format(at)));
                out.add("  之后从这里继续；/rewind <turnId> [原因] 可再次回退（不撤销工具副作用）");
            } else {
                out.add("（没有回退标记；/rewind <turnId> [原因] 可回退到某个 turn）");
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（历史解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/data`：渠道限流与压力表。429 高亮为"被限"，403 视为"已进风控"。 */
    public static List<String> channels(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/metrics/channels 不可用）");
        try {
            var root = JsonUtils.parseObject(json);
            var observed = root.getArray("observed");
            var out = new ArrayList<String>();
            out.add(String.format("%-30s %6s %8s %7s %6s %7s", "渠道", "rate/s", "请求", "429", "403", "均耗时"));
            if (observed != null) {
                for (int i = 0; i < observed.size(); i++) {
                    var o = observed.getObject(i);
                    long r429 = num(o, "status429");
                    long r403 = num(o, "status403");
                    double rate = dbl(o, "ratePerSecond");
                    String flag = r403 > 0 ? " ⚠风控" : (r429 > 0 ? " ⚠限流" : "");
                    out.add(String.format("%-30s %6s %8d %7d %6d %6dms%s",
                        cut(str(o, "host"), 30),
                        rate < 0 ? "未配" : String.valueOf((long) rate),
                        num(o, "requests"), r429, r403, num(o, "avgMillis"), flag));
                }
            }
            if (out.size() == 1) out.add("（还没有请求 —— 启动后跑过一次采集才会有数据）");
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** 时间字段：先按 ISO 字符串解析，退化到 epoch 毫秒，都没有返回 null。 */
    private static Instant instant(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            String s = o.getString(k);
            if (s != null && !s.isBlank()) return Instant.parse(s);
        } catch (RuntimeException ignored) { }
        long v = num(o, k);
        return v > 0 ? Instant.ofEpochMilli(v) : null;
    }

    /** `/model`：LLM 用量与缓存命中。 */
    public static List<String> llm(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/metrics/llm 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            var out = new ArrayList<String>();
            long req = num(r, "requests");
            out.add(String.format("请求 %d 次 · prompt %d tok · completion %d tok",
                req, num(r, "promptTokens"), num(r, "completionTokens")));
            double hit = dbl(r, "cacheHitRate");
            out.add(hit < 0 ? "缓存命中率：未上报（provider 不支持）"
                : String.format("缓存命中率 %.1f%% · 命中 %d / 未命中 %d tok",
                    hit * 100, num(r, "cacheHitTokens"), num(r, "cacheMissTokens")));
            double first = dbl(r, "avgFirstTokenMs");
            if (first >= 0) {
                out.add(String.format("首 token 平均 %.0fms · 最慢 %.0fms", first, dbl(r, "maxFirstTokenMs")));
            }
            var byModel = r.getObject("byModel");
            if (byModel != null && !byModel.isEmpty()) {
                out.add("按模型：");
                // 值可能是**数字**（调用次数）也可能是对象（不同版本不同）：一律 get() 后转字符串，
                // 用 getObject() 会在数字上抛 "Expected a JSON object, found a number"（实测踩到）
                for (String k : byModel.keySet()) out.add("  " + k + " → " + byModel.get(k));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/bt` 进度：一行。 */
    public static String backtestProgress(String json) {
        if (json == null || json.isBlank()) return "（取不到回测进度）";
        try {
            var r = JsonUtils.parseObject(json);
            long cur = num(r, "currentDay");
            long tot = num(r, "totalDays");
            boolean running = Boolean.TRUE.equals(r.getBoolean("running"));
            String date = str(r, "date");
            // 失败原因编码在 date 里（tracker 的既有约定：`ERROR: xxx`）。
            // 之前只看到"未在运行"，用户无从知道为什么 —— 这是必须显示的信息。
            if (date != null && date.startsWith("ERROR:")) {
                return "✗ 回测失败：" + date.substring(6).strip();
            }
            String state = str(r, "state");
            String error = str(r, "error");
            if ("CANCELLED".equals(state)) return "⏹ 回测已取消";
            if (error != null && !error.isBlank()) return "✗ 回测失败：" + oneLine(error);
            if (tot > 0) {
                return String.format("⏳ %s %d/%d (%d%%) %s",
                    str(r, "strategyId"), cur, tot, cur * 100 / tot, date == null ? "" : date);
            }
            return running ? "⏳ 启动中…" : "（回测未在运行）";
        } catch (RuntimeException e) {
            return "（解析失败：" + e.getMessage() + "）";
        }
    }

    /** 命令结果：结构化接口 → 人读的一行/几行，不打印整份 JSON。 */
    public static List<String> commandResult(String json) {
        if (json == null || json.isBlank()) return List.of("（命令响应不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            String status = str(r, "status");
            String message = str(r, "message");
            if (message == null || message.isBlank()) message = str(r, "error");
            if (message == null || message.isBlank()) message = "命令未返回说明";
            boolean ok = "OK".equals(status) || "PARTIAL".equals(status);
            var out = new ArrayList<String>();
            out.add((ok ? "✓ " : "✗ ") + message);
            var data = r.getObject("data");
            if (data != null && data.containsKey("scanned")) {
                out.add("扫描 " + num(data, "scanned")
                    + " · 回填 " + num(data, "filled")
                    + " · 未到期 " + num(data, "skippedNotMature")
                    + " · 无数据 " + num(data, "skippedNoData"));
            }
            if (data != null && data.containsKey("calibration")) {
                var cal = data.getArray("calibration");
                if (cal != null) {
                    for (int i = 0; i < cal.size(); i++) {
                        var c = cal.getObject(i);
                        Double claimed = c.getDouble("claimedAvgPercent");
                        out.add("  " + str(c, "band") + "：宣称 "
                            + (claimed == null ? "—" : String.format("%.1f%%", claimed))
                            + " → 实际 " + rate(c.getDouble("actualHitRate"))
                            + "（" + num(c, "samples") + " 条）");
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（命令响应解析失败：" + e.getMessage() + "）");
        }
    }

    /** `/audit`：命令审计的定宽表格（来源/状态由服务端过滤）。 */
    public static List<String> audit(String json) {
        if (json == null || json.isBlank()) return List.of("（/api/commands/audit 不可用）");
        try {
            var r = JsonUtils.parseObject(json);
            long total = num(r, "total");
            int count = (int) num(r, "count");
            var out = new ArrayList<String>();
            out.add("命令审计 · 共 " + total + " 条" + (count == 0 ? "（当前筛选无记录）" : ""));
            var arr = r.getArray("audit");
            if (arr == null || arr.isEmpty()) return out;
            out.add(String.format("  %-11s %-6s %-22s %-10s %s",
                "时间", "来源", "命令", "状态", "消息"));
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                String at = str(o, "createdAt");
                Instant time = null;
                try { if (at != null) time = Instant.parse(at); }
                catch (RuntimeException ignored) { }
                out.add(String.format("  %-11s %-6s %-22s %-10s %s",
                    time == null ? cut(at, 11) : TIME.format(time),
                    cut(str(o, "origin"), 6),
                    cut(str(o, "command"), 22),
                    cut(str(o, "status"), 10),
                    cut(str(o, "message"), 48)));
            }
            if (Boolean.TRUE.equals(r.getBoolean("hasMore"))) {
                long next = num(r, "offset") + count;
                out.add("  …还有更多；用 /audit [origin] [status] <limit> " + next + " 继续");
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（命令审计解析失败：" + e.getMessage() + "）");
        }
    }

    /** 质量档位的固定展示顺序：同一份数据在 Web 与 TUI 上顺序一致。 */
    private static final List<String> QUALITY_ORDER =
        List.of("OK", "PARTIAL", "DEGRADED", "FAILED", "UNKNOWN");

    /**
     * `/report`：准确率报告（账本统计 + 待回填摘要）。
     *
     * <p>与 Web `/reports` 共用同一份接口与口径；TUI 只做定宽文本，不另算数字。
     * **没有可用样本时明确说"暂无可统计样本"**，不打印 0% —— 未回填不是失败。
     *
     * @param statsJson   `/api/ledger/stats`
     * @param pendingJson `/api/ledger/pending`，可为 null（待回填接口不可用）
     */
    public static List<String> accuracyReport(String statsJson, String pendingJson) {
        if (statsJson == null || statsJson.isBlank()) {
            return List.of("（/api/ledger/stats 不可用）");
        }
        try {
            var r = JsonUtils.parseObject(statsJson);
            var out = new ArrayList<String>();
            String account = str(r, "account");
            String source = str(r, "source");
            String label = "backtest".equals(source) ? "回测样本" : "真实诊断";
            out.add("准确率报告 · " + label
                + (account == null || account.isBlank() ? "" : " · " + account));
            int total = (int) num(r, "totalRows");
            int excluded = (int) num(r, "excludedRows");
            int directional = (int) num(r, "directionalTotal");
            int unknownConfidence = (int) num(r, "unknownConfidenceRows");
            out.add(String.format("可用 %d · 排除 %d · 方向样本 %d · 未知置信度 %d",
                total, excluded, directional, unknownConfidence));

            var quality = r.getObject("qualityCounts");
            if (quality != null && !quality.isEmpty()) {
                out.add("质量：" + qualityText(quality));
            }

            if (total == 0) {
                out.add("⚠ 暂无可统计样本（未回填不是 0% 胜率）");
            } else {
                appendBuckets(out, "策略统计", r.getArray("byStrategy"));
                appendBuckets(out, "持有期统计", r.getArray("byHorizon"));
                appendCalibration(out, r.getArray("calibration"));
            }

            if ("backtest".equals(source)) {
                out.add("待回填：回测样本不适用");
            } else {
                appendPending(out, pendingJson);
            }

            var notes = r.getArray("notes");
            if (notes != null && !notes.isEmpty()) {
                out.add("口径：");
                for (int i = 0; i < notes.size(); i++) {
                    String note = notes.getString(i);
                    if (note != null && !note.isBlank()) out.add("  · " + note);
                }
            }
            return out;
        } catch (RuntimeException e) {
            return List.of("（准确率报告解析失败：" + e.getMessage() + "）");
        }
    }

    private static String qualityText(com.jujin.freeway.commons.json.JsonObject q) {
        var parts = new ArrayList<String>();
        for (String key : QUALITY_ORDER) {
            if (q.containsKey(key)) parts.add(key + " " + num(q, key));
        }
        for (String key : q.keySet()) {
            if (!QUALITY_ORDER.contains(key)) parts.add(key + " " + num(q, key));
        }
        return String.join(" · ", parts);
    }

    private static void appendBuckets(List<String> out, String title,
                                      com.jujin.freeway.commons.json.JsonArray arr) {
        out.add(title + "：");
        if (arr == null || arr.isEmpty()) {
            out.add("  （暂无分组数据）");
            return;
        }
        out.add(String.format("  %-12s %5s %9s %9s %10s %s",
            "分组", "样本", "方向命中", "超额命中", "平均置信", "结论"));
        for (int i = 0; i < arr.size(); i++) {
            var o = arr.getObject(i);
            out.add(String.format("  %-12s %5d %9s %9s %10s %s",
                cut(str(o, "key"), 12), num(o, "samples"),
                rate(o.getDouble("directionHitRate")), rate(o.getDouble("excessHitRate")),
                rate(o.getDouble("avgConfidence")),
                Boolean.TRUE.equals(o.getBoolean("sufficient")) ? "足够" : "不足"));
        }
    }

    private static void appendCalibration(List<String> out,
                                          com.jujin.freeway.commons.json.JsonArray arr) {
        out.add("置信度校准：");
        if (arr == null || arr.isEmpty()) {
            out.add("  （暂无可校准样本）");
            return;
        }
        out.add(String.format("  %-8s %5s %10s %10s %s",
            "区间", "样本", "宣称", "实际命中", "结论"));
        for (int i = 0; i < arr.size(); i++) {
            var o = arr.getObject(i);
            Double claimed = o.getDouble("claimedAvgPercent");
            out.add(String.format("  %-8s %5d %10s %10s %s",
                cut(str(o, "band"), 8), num(o, "samples"),
                claimed == null ? "—" : String.format("%.1f%%", claimed),
                rate(o.getDouble("actualHitRate")),
                Boolean.TRUE.equals(o.getBoolean("sufficient")) ? "足够" : "不足"));
        }
    }

    private static void appendPending(List<String> out, String pendingJson) {
        if (pendingJson == null || pendingJson.isBlank()) {
            out.add("待回填：（/api/ledger/pending 不可用）");
            return;
        }
        try {
            var r = JsonUtils.parseObject(pendingJson);
            int count = (int) num(r, "count");
            if (count == 0) {
                out.add("待回填：0 条");
                return;
            }
            var arr = r.getArray("pending");
            String earliest = null;
            int due = 0;
            var preview = new ArrayList<com.jujin.freeway.commons.json.JsonObject>();
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    String date = str(o, "dueDate");
                    if (date != null && (earliest == null || date.compareTo(earliest) < 0)) {
                        earliest = date;
                    }
                    if (num(o, "daysUntilDue") <= 0) due++;
                    preview.add(o);
                }
            }
            preview.sort(java.util.Comparator.comparing(
                o -> str(o, "dueDate") == null ? "9999-12-31" : str(o, "dueDate")));
            String line = "待回填：" + count + " 条";
            if (earliest != null) line += " · 最早到期 " + earliest;
            if (due > 0) line += " · 已到期 " + due;
            out.add(line);
            for (int i = 0; i < Math.min(3, preview.size()); i++) {
                var o = preview.get(i);
                out.add("  " + str(o, "dueDate") + "  " + str(o, "ticker") + " "
                    + str(o, "strategy") + " " + str(o, "decision")
                    + "  " + str(o, "quality"));
            }
        } catch (RuntimeException e) {
            out.add("待回填：（解析失败：" + e.getMessage() + "）");
        }
    }

    /** `-1/null` 是"没有可计算样本"，不能打印成 0%。 */
    private static String rate(Double v) {
        return v == null || v < 0 ? "—" : String.format("%.1f%%", v * 100);
    }

    private static String orUnknown(String s) {
        return s == null || s.isBlank() ? "?" : s;
    }

    private static String yesNo(boolean v) {
        return v ? "是" : "否";
    }

    private static boolean bool(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return Boolean.TRUE.equals(o.getBoolean(k));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").strip();
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, Math.max(0, n - 1)) + "…";
    }

    private static String str(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getString(k);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long num(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getLong(k);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            return o.getDouble(k);
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
