package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TUI 的 HITL 审批流：待审批读取、逐项决策、恢复过程流、批量决策与列表渲染。
 *
 * <p>从 {@link TuiMain} 抽出；对话编排（何时进入审批、是否重发）仍留在 TuiMain，
 * 这里只负责“怎么问、怎么提交、怎么跟过程流”。
 */
final class TuiApprovalController {

    private final TuiMain owner;
    private final TuiSessionController sessions;

    TuiApprovalController(TuiMain owner, TuiSessionController sessions) {
        this.owner = owner;
        this.sessions = sessions;
    }

    record PendingApproval(String approvalId, List<Call> calls) {
        record Call(String callId, String tool) { }
    }

    record DecisionResult(boolean resumed, String text, boolean awaitingUser) { }

    record ResumeView(boolean sawText, List<String> awaiting) { }
    record DecisionStream(DecisionResult response, ResumeView view) { }

    PendingApproval getPendingApproval(String sessionId) {
        try {
            var req = owner.request("/api/sessions/" + TuiMain.encode(sessionId) + "/approvals/pending")
                .timeout(Duration.ofSeconds(5)).GET().build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) return null;
            var root = JsonUtils.parseObject(resp.body());
            var a = root == null ? null : root.getObject("approval");
            if (a == null) return null;
            var calls = new java.util.ArrayList<PendingApproval.Call>();
            var decisions = a.getObject("decisions");
            var arr = a.getArray("calls");
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var c = arr.getObject(i);
                    if (c == null || !"ASK".equalsIgnoreCase(c.getString("decision"))) continue;
                    String callId = c.getString("callId");
                    // 已决策的调用仍在 calls 里；按 decisions 过滤，批量循环才不会重复提交。
                    if (callId != null && decisions != null
                        && decisions.containsKey(callId)) continue;
                    calls.add(new PendingApproval.Call(callId, c.getString("tool")));
                }
            }
            return new PendingApproval(a.getString("approvalId"), List.copyOf(calls));
        } catch (Exception e) {
            return null;
        }
    }

    DecisionResult postDecision(Terminal t, String sessionId, String approvalId,
                               String callId, boolean granted) {
        try {
            var body = "{\"callId\":\"" + TuiMain.esc(callId) + "\",\"granted\":" + granted
                + ",\"hitl\":true}";
            var req = owner.request("/api/sessions/" + TuiMain.encode(sessionId)
                    + "/approvals/" + TuiMain.encode(approvalId) + "/decide")
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                TuiMain.t(t, "✗ 审批失败：HTTP " + resp.statusCode());
                return null;
            }
            var root = JsonUtils.parseObject(resp.body());
            if (root == null) return new DecisionResult(false, null, false);
            return new DecisionResult(Boolean.TRUE.equals(root.getBoolean("resumed")),
                root.getString("text"),
                Boolean.TRUE.equals(root.getBoolean("awaitingUser")));
        } catch (Exception e) {
            TuiMain.t(t, "✗ 审批失败：" + e.getMessage());
            return null;
        }
    }

    void postApproval(Terminal t, String sessionId, String tool, boolean granted) {
        try {
            var body = "{\"tool\":\"" + TuiMain.esc(tool) + "\",\"granted\":" + granted + "}";
            var req = owner.request("/api/sessions/" + TuiMain.encode(sessionId) + "/approvals")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("⚠ 授权记录失败：HTTP " + resp.statusCode());
                t.writer().flush();
            }
        } catch (Exception e) {
            t.writer().println("⚠ 授权记录失败：" + e.getMessage());
            t.writer().flush();
        }
    }

    void approvalsCommand(Terminal t, String args) {
        String sid = owner.sessionId();
        String[] a = args.isBlank() ? new String[0] : args.strip().split("\\s+");
        if (a.length > 0) {
            String action = a[0].toLowerCase(java.util.Locale.ROOT);
            if ("approve-all".equals(action) || "deny-all".equals(action)) {
                decideAllApprovals(t, sid, "approve-all".equals(action));
                return;
            }
            if ("approve".equals(action) || "allow".equals(action)
                    || "deny".equals(action)) {
                boolean granted = !"deny".equals(action);
                if (a.length == 1 || "all".equalsIgnoreCase(a[1])) {
                    // /approvals approve / deny 不带 callId 时一次处理全部，
                    // 与 /approve / /deny 简写保持同一语义。
                    decideAllApprovals(t, sid, granted);
                } else {
                    decideApproval(t, sid, a[1], granted);
                }
                return;
            }
        }
        // 兼容 /approvals <sessionId> 查看其他会话；无参数看当前会话。
        printApprovals(t, a.length > 0 ? a[0] : sid);
    }

    void approveCommand(Terminal t, String args) {
        String arg = args == null ? "" : args.strip();
        if (arg.isBlank() || "all".equalsIgnoreCase(arg)) {
            decideAllApprovals(t, owner.sessionId(), true);
        } else {
            decideApproval(t, owner.sessionId(), arg, true);
        }
    }

    void denyCommand(Terminal t, String args) {
        String arg = args == null ? "" : args.strip();
        if (arg.isBlank() || "all".equalsIgnoreCase(arg)) {
            decideAllApprovals(t, owner.sessionId(), false);
        } else {
            decideApproval(t, owner.sessionId(), arg, false);
        }
    }

    /**
     * 最后一个决策会触发服务端 resume；在发请求前先起一个事件流跟随线程。
     * HTTP decide 是同步的（服务端要等恢复轮跑完才返回），所以不能等响应再订阅。
     */
    DecisionStream decideWithStream(Terminal t, String sessionId, String approvalId,
                                     String callId, boolean granted) {
        var status = sessions.queueSnapshot(sessionId);
        if (status == null) {
            // 旧服务端/状态接口异常：至少保留同步决策，不能因此拒绝审批。
            return new DecisionStream(postDecision(t, sessionId, approvalId, callId, granted), null);
        }
        final long afterSeq = Math.max(status.lastSeq(), owner.eventCursor(sessionId));
        long startedAt = System.currentTimeMillis();
        var stop = new AtomicBoolean(false);
        var control = new SessionEventClient.StreamControl();
        var view = new java.util.concurrent.atomic.AtomicReference<ResumeView>();
        Thread follower = Thread.ofVirtual().start(
            () -> view.set(streamResume(sessionId, afterSeq, startedAt, t, stop, control)));
        t.writer().println("⏳ 已提交恢复，订阅过程流…");
        t.writer().flush();
        DecisionResult response;
        try {
            response = postDecision(t, sessionId, approvalId, callId, granted);
        } catch (RuntimeException e) {
            stop.set(true);
            control.close();
            throw e;
        }
        if (response == null) {
            stop.set(true);
            control.close();
        }
        try {
            // 正常恢复轮会以 turn_state IDLE 自行结束；先给它一点时间把最后的
            // 正文/账单事件读完，再强制收口。
            follower.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (follower.isAlive()) {
            stop.set(true);
            // stop 只会在读到下一帧时生效；关闭 body 才能真正唤醒阻塞 readLine。
            control.close();
            follower.interrupt();
            try { follower.join(500); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        var v = view.get();
        if (response != null && response.text() != null && !response.text().isBlank()
                && (v == null || !v.sawText())) {
            t.writer().println();
            t.writer().println(response.text());
        }
        return new DecisionStream(response, v);
    }

    /** HITL resume 的事件流：只渲染过程与最终正文，退出/审批由调用方处理。 */
    private ResumeView streamResume(String sessionId, long after, long startedAt,
                                    Terminal t, AtomicBoolean stop,
                                    SessionEventClient.StreamControl control) {
        final var awaiting = new java.util.concurrent.atomic.AtomicReference<List<String>>(List.of());
        final var sawText = new AtomicBoolean(false);
        final var deltaTurn = new java.util.concurrent.atomic.AtomicReference<String>("");
        final var atLineStart = new AtomicBoolean(true);
        var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
        var markdown = new MarkdownRenderer(mdWidth, TuiMain.ansiColors(t));
        try {
            var options = new SessionEventClient.Options(
                after, 2, 500,
                seq -> owner.noteEventSeq(sessionId, seq), () -> stop.get());
            owner.events().stream(owner.account(), sessionId, options, frame -> {
                if (after == 0 && frame.at() > 0 && frame.at() < startedAt - 1000) return;
                if ("message".equals(frame.type())) {
                    String role = String.valueOf(frame.data().getOrDefault("role", ""));
                    String text = String.valueOf(frame.data().getOrDefault("text", ""));
                    if ("assistant".equals(role) && !text.isBlank()) {
                        String tid = String.valueOf(frame.data().getOrDefault("turnId", ""));
                        if (!tid.equals(deltaTurn.get())) {
                            if (!atLineStart.get()) t.writer().println();
                            t.writer().println("▸ " + text.strip());
                            atLineStart.set(true);
                            sawText.set(true);
                            t.writer().flush();
                        }
                    }
                    return;
                }
                if ("turn_state".equals(frame.type())) {
                    String st = String.valueOf(frame.data().get("state"));
                    TuiMain.captureAwaiting(frame, awaiting);
                    if ("IDLE".equals(st) || "AWAITING_USER".equals(st)) stop.set(true);
                }
                if ("finished".equals(frame.type()) || "turn_state".equals(frame.type())) {
                    for (var l : markdown.flush()) TuiMain.printRendered(t, l, atLineStart);
                    t.writer().flush();
                }
                if ("model_delta".equals(frame.type())) {
                    String text = frame.data() == null ? "" : String.valueOf(
                        frame.data().getOrDefault("text", ""));
                    if (!text.isBlank()) {
                        deltaTurn.set(String.valueOf(frame.data().getOrDefault("turnId", "")));
                        sawText.set(true);
                        for (var l : markdown.feed(text)) TuiMain.printRendered(t, l, atLineStart);
                        t.writer().flush();
                    }
                    return;
                }
                for (var line : TuiRenderer.render(frame).lines()) {
                    if (line.inline()) {
                        t.writer().print(line.text());
                    } else {
                        if (!atLineStart.get()) t.writer().println();
                        t.writer().println(line.text());
                        atLineStart.set(true);
                    }
                    if (line.inline()) atLineStart.set(false);
                    t.writer().flush();
                }
            }, control);
        } catch (Exception e) {
            if (!stop.get() && (control == null || !control.isClosed())) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                t.writer().println("✗ HITL 过程流中断：" + why);
                t.writer().flush();
            }
        } finally {
            stop.set(true);
            if (control != null) control.close();
        }
        return new ResumeView(sawText.get(), awaiting.get());
    }

    /** 按当前待定调用逐个决策；最后一个会让服务端 resume。 */
    private void decideAllApprovals(Terminal t, String sessionId, boolean granted) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        var pending = getPendingApproval(sessionId);
        if (pending == null) {
            t.writer().println("✗ 读取待审批失败（会话不存在或接口不可用）");
            t.writer().flush();
            return;
        }
        if (pending.calls().isEmpty()) {
            t.writer().println("✓ 当前没有待定审批调用");
            t.writer().flush();
            return;
        }
        int done = 0;
        int total = pending.calls().size();
        for (int i = 0; i < total; i++) {
            var call = pending.calls().get(i);
            boolean finalCall = i == total - 1;
            DecisionStream streamed = finalCall
                ? decideWithStream(t, sessionId, pending.approvalId(), call.callId(), granted)
                : new DecisionStream(postDecision(t, sessionId, pending.approvalId(),
                    call.callId(), granted), null);
            var response = streamed.response();
            if (response == null) {
                t.writer().println("✗ 已处理 " + done + "/" + total + " 个，停止");
                t.writer().flush();
                return;
            }
            done++;
            if (response.resumed()) {
                if (response.text() != null && !response.text().isBlank()
                        && (streamed.view() == null || !streamed.view().sawText())) {
                    t.writer().println();
                    t.writer().println(response.text());
                }
                t.writer().println(granted
                    ? "✓ 已批准全部 " + done + " 个调用并继续"
                    : "✓ 已拒绝全部 " + done + " 个调用并继续");
                if (response.awaitingUser()) {
                    t.writer().println("⏸ 又产生了新的待审批项，用 /approvals 查看");
                }
                t.writer().flush();
                return;
            }
        }
        t.writer().println("✓ 已记录 " + done + " 个决策；若仍有待定，用 /approvals 查看");
        t.writer().flush();
    }

    private void decideApproval(Terminal t, String sessionId, String callId, boolean granted) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        var pending = getPendingApproval(sessionId);
        if (pending == null) {
            t.writer().println("✗ 读取待审批失败（会话不存在或接口不可用）");
            t.writer().flush();
            return;
        }
        String chosen;
        if (callId.isBlank()) {
            if (pending.calls().size() != 1) {
                t.writer().println("有 " + pending.calls().size()
                    + " 个待审批调用，请指定 callId（见 /approvals）");
                t.writer().flush();
                return;
            }
            chosen = pending.calls().get(0).callId();
        } else {
            chosen = callId;
        }
        var call = pending.calls().stream()
            .filter(c -> chosen.equals(c.callId())).findFirst().orElse(null);
        if (call == null) {
            t.writer().println("✗ callId 不在待审批列表：" + chosen);
            t.writer().flush();
            return;
        }
        boolean finalCall = pending.calls().size() == 1;
        DecisionStream streamed = finalCall
            ? decideWithStream(t, sessionId, pending.approvalId(), call.callId(), granted)
            : new DecisionStream(postDecision(t, sessionId, pending.approvalId(), call.callId(), granted), null);
        var response = streamed.response();
        if (response == null) return;
        if (response.text() != null && !response.text().isBlank()
                && (streamed.view() == null || !streamed.view().sawText())) {
            t.writer().println();
            t.writer().println(response.text());
        }
        if (response.resumed()) {
            t.writer().println(granted ? "✓ 已允许并继续" : "✓ 已拒绝并继续");
        } else {
            t.writer().println("✓ 决策已记录；还有待定调用，用 /approvals 查看");
        }
        if (response.awaitingUser()) {
            t.writer().println("⏸ 又产生了新的待审批项，用 /approvals 查看");
        }
        t.writer().flush();
    }

    void printApprovals(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /approvals <id>）");
            t.writer().flush();
            return;
        }
        var body = owner.get("/api/sessions/" + TuiMain.encode(sessionId) + "/approvals/pending");
        for (String line : TuiPanels.approvals(body, sessionId)) {
            t.writer().println(line);
        }
        if (body != null && body.contains("\"pending\":true")) {
            t.writer().println("  → /approvals approve|deny <callId> 直接决策");
        }
        t.writer().flush();
    }
}
