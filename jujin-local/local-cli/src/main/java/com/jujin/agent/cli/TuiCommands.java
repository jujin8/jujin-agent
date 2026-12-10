package com.jujin.agent.cli;

import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * TUI 的常驻面板与"查看类"命令 —— 从 {@link TuiMain} 抽出。
 *
 * <p>两类东西放在一起：<b>状态栏/启动提示</b>（每条命令之后都要重画，必须便宜）
 * 与 <b>查看类命令</b>（/run、/run-cancel、/watch、/rewind）。它们不参与会话状态机，
 * 只读服务端 + 排版；抽出来之后 {@link TuiMain} 只剩启动、会话切换与审批/问题桥接。
 */
final class TuiCommands {

    private final TuiMain owner;

    TuiCommands(TuiMain owner) {
        this.owner = owner;
    }

    /** 状态栏：**只在 IDLE 打一行**（不占固定行）。 */
    void printStatus(Terminal t) {
        String online = owner.healthy() ? "● 在线" : "○ 离线";
        // setup 状态自带 20s 缓存；默认不触发网络探测。不能用 /api/metrics/llm
        // 的请求数冒充“已配置”，也不能每个提示符都打一次 setup status。
        String llm = "LLM ?";
        String data = "";
        var s = owner.setup().status(false);
        if (s != null && s.available()) {
            if (!s.configured()) {
                llm = "LLM ✗（缺 API Key）";
            } else if (s.missingConfig()) {
                llm = "LLM !（配置不完整）";
            } else if (s.ready()) {
                llm = "LLM ✓";
            } else if (!"UNKNOWN".equalsIgnoreCase(s.health())) {
                llm = "LLM !（" + s.healthLabel() + "）";
            } else {
                llm = "LLM ?（" + s.healthLabel() + "）";
            }
            // percent 是**回填进度**，不是行情覆盖度；写“数据”会让已有数据的
            // 会话显示成“数据 0%”。只读的 data_coverage 才有覆盖度口径。
            data = " · 回填 " + s.percent() + "%";
        } else {
            // cloud/旧后端没有 setup 接口：保留用量兜底。
            try {
                var resp = owner.get("/api/metrics/llm");
                if (resp != null && resp.contains("\"requests\"")) {
                    var m = Pattern.compile("\"requests\":(\\d+)").matcher(resp);
                    llm = m.find() && Long.parseLong(m.group(1)) > 0 ? "LLM ✓" : "LLM ?（还没调过）";
                }
            } catch (Exception ignored) { }
        }
        String session = owner.sessionId() == null ? "main" : owner.sessionId();
        String title = String.format("%s · %s · %s%s · 会话 %s    ⏎ 发送  / 命令  Ctrl+C 中断",
            online, owner.account(), llm, data, session);
        t.writer().println("\u001b[2m" + title + "\u001b[0m");
        t.writer().flush();
    }

    /**
     * 数据抽屉（M1 版）：**用真实存在的端点**，缺的就明说缺。
     *
     * <p>/api/data/coverage 后端没有（404）—— 之前设计里写了它，属于"设计时假设"。
     * 现在改为：/api/metrics/channels（渠道限流与 429）+ 明确提示"覆盖度请看 Web 或 sqlite3"，
     * 而不是给一个假装有数据的空面板。
     */
    void printDataCoverage(Terminal t) {
        for (String line : TuiPanels.channels(owner.get("/api/metrics/channels"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** 启动时只提示存在待处理项，不阻塞输入；详情用 /approvals、/questions。 */
    void printPendingOnStart(Terminal t) {
        String sid = owner.sessionId();
        if (sid == null || sid.isBlank()) return;
        var pending = owner.approvals().getPendingApproval(sid);
        if (pending != null && !pending.calls().isEmpty()) {
            t.writer().println("⏸ 有 " + pending.calls().size()
                + " 个待审批工具 —— /approvals 查看");
        }
        var questions = owner.pendingQuestions(sid);
        if (!questions.isEmpty()) {
            t.writer().println("❓ 有 " + questions.size()
                + " 个待答问题 —— /questions 查看");
        }
        var q = owner.sessions().queueSnapshot(sid);
        if (q != null && (q.queued() > 0 || q.inflight() > 0 || q.running())) {
            String queueText = q.queued() > 0 ? "有 " + q.queued() + " 条排队消息" : "";
            if (q.inflight() > 0 || q.running()) {
                queueText += (queueText.isEmpty() ? "" : " / ") + "1 轮正在执行";
            }
            if (q.paused()) queueText += "（队列已暂停）";
            t.writer().println("⏸ " + queueText + " —— /continue 继续并订阅");
        }
        t.writer().flush();
    }

    void runCommand(Terminal t, String args) {
        String arg = args == null ? "" : args.strip();
        if (arg.startsWith("cancel ")) {
            cancelRun(t, arg.substring("cancel ".length()).strip());
            return;
        }
        if (arg.isBlank()) {
            t.writer().println("用法：/run <runId>（深度诊断提交后会返回 runId）");
            t.writer().flush();
            return;
        }
        for (String line : TuiPanels.run(owner.get("/api/runs/" + TuiMain.encode(arg)))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void cancelRun(Terminal t, String runId) {
        if (runId == null || runId.isBlank()) {
            t.writer().println("用法：/run-cancel <runId>（先用 /run <runId> 确认状态）");
            t.writer().flush();
            return;
        }
        try {
            var req = owner.request("/api/runs/" + TuiMain.encode(runId) + "/cancel")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() == 200 || resp.statusCode() == 409) {
                for (String line : TuiPanels.runCancel(body)) t.writer().println(line);
            } else {
                t.writer().println("✗ 取消请求失败：HTTP " + resp.statusCode()
                    + " " + TuiMain.oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 取消请求失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void printWatch(Terminal t) {
        for (String line : TuiPanels.watch(owner.get("/api/watch"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void rewind(Terminal t, String args, LineReader reader) {
        rewind(t, args, prompt -> owner.askYesNo(reader, prompt));
    }

    /**
     * 回退前确认。抽成 Predicate 是为了测试能在不伪造 JLine 终端的情况下覆盖
     * "确认前不发请求"这条最关键的安全语义。
     */
    void rewind(Terminal t, String args, java.util.function.Predicate<String> confirm) {
        String[] a = args == null || args.isBlank()
            ? new String[0] : args.split("\\s+", 2);
        String turnId = a.length > 0 ? a[0].strip() : "";
        if (turnId.isBlank()) {
            t.writer().println("用法：/rewind <turnId> [原因]");
            t.writer().flush();
            return;
        }
        String sid = owner.sessionId();
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        String reason = a.length > 1 ? a[1].strip() : "";
        t.writer().println("↩ 将回退到 " + turnId
            + (reason.isBlank() ? "" : "（原因：" + reason + "）"));
        t.writer().println("  ⚠ 只截断之后的对话上下文；报告、记忆、自选、账本、账单和已执行工具不会撤销");
        t.writer().flush();
        if (!confirm.test("确认回退？[y/N]：")) {
            t.writer().println("已取消，未修改会话");
            t.writer().flush();
            return;
        }
        try {
            var body = "{\"throughTurnId\":\"" + TuiMain.esc(turnId)
                + "\",\"reason\":\"" + TuiMain.esc(reason) + "\"}";
            var req = owner.request("/api/sessions/" + TuiMain.encode(sid) + "/rewind")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            var out = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 回退失败：HTTP " + resp.statusCode() + " " + TuiMain.oneLine(out));
                t.writer().flush();
                return;
            }
            t.writer().println("↩ 已回退到 " + turnId + "；对话上下文已截断");
            t.writer().println("  ⚠ 报告、记忆、自选、账本、账单和已执行工具副作用不会撤销");
            t.writer().flush();
        } catch (Exception e) {
            t.writer().println("✗ 回退失败：" + e.getMessage());
            t.writer().flush();
        }
    }
}
