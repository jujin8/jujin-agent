package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.terminal.Terminal;

/**
 * TUI 的会话视图：列表、切换、新建、历史、状态与队列快照。
 *
 * <p>从 {@link TuiMain} 抽出；这里只做 HTTP 读取与渲染，不碰对话/审批状态机。
 * 队列快照同时被 /continue、审批恢复和启动提示复用 —— 放一处避免三套解析。
 */
final class TuiSessionController {

    private final TuiMain owner;

    TuiSessionController(TuiMain owner) {
        this.owner = owner;
    }

    record QueueSnapshot(int queued, int inflight, boolean running,
                         boolean paused, long lastSeq) {
        /** paused 时排队的不会自己动；但正在收尾的轮次仍值得等。 */
        boolean hasWork() {
            return inflight > 0 || running || (!paused && queued > 0);
        }
    }

    void printSessions(Terminal t) {
        String body = owner.get("/api/sessions");
        var ids = TuiCompleter.sessionIds(body);
        if (ids != null) {
            owner.completer().updateSessions(ids);
            owner.completer().addSession(owner.sessionId());
        }
        for (String line : TuiPanels.sessions(body, owner.sessionId())) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void useSession(Terminal t, String sessionId) {
        if (sessionId.isBlank()) {
            t.writer().println("用法：/use <sessionId>（先用 /sessions 查看）");
            t.writer().flush();
            return;
        }
        if (!TuiMain.validSessionId(sessionId)) {
            t.writer().println("✗ 非法会话 id：" + sessionId);
            t.writer().flush();
            return;
        }
        String status = owner.get("/api/sessions/" + TuiMain.encode(sessionId) + "/status");
        if (status == null) {
            t.writer().println("✗ 会话不存在：" + sessionId + "（新建请用 /new，再发一条消息）");
            t.writer().flush();
            return;
        }
        owner.switchSession(sessionId);
        t.writer().println("✓ 已切换到会话 " + sessionId);
        for (String line : TuiPanels.sessionStatus(status)) t.writer().println(line);
        t.writer().flush();
    }

    void newSession(Terminal t, String requestedId) {
        String sessionId = requestedId.isBlank() ? TuiMain.newSessionId() : requestedId.strip();
        if (!TuiMain.validSessionId(sessionId)) {
            t.writer().println("✗ 非法会话 id：" + sessionId
                + "（只允许字母、数字、点、下划线、短横线，最长 64）");
            t.writer().flush();
            return;
        }
        owner.switchSession(sessionId);
        t.writer().println("✓ 新会话 " + sessionId + "（发送下一条消息后落盘）");
        t.writer().flush();
    }

    void printHistory(Terminal t, String sessionId) {
        String sid = sessionId == null || sessionId.isBlank() ? owner.sessionId() : sessionId;
        for (String line : TuiPanels.history(owner.get("/api/chat/history"), sid)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void printSessionStatus(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /status <id>）");
            t.writer().flush();
            return;
        }
        for (String line : TuiPanels.sessionStatus(owner.get(
                "/api/sessions/" + TuiMain.encode(sessionId) + "/status"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    QueueSnapshot queueSnapshot(String sessionId) {
        try {
            var json = owner.get("/api/sessions/" + TuiMain.encode(sessionId) + "/status");
            if (json == null || json.isBlank()) return null;
            var r = JsonUtils.parseObject(json);
            if (r == null) return null;
            return new QueueSnapshot(
                (int) num(r, "queued"), (int) num(r, "inflight"),
                Boolean.TRUE.equals(r.getBoolean("running")),
                Boolean.TRUE.equals(r.getBoolean("queuePaused")),
                num(r, "lastSeq"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long num(JsonObject o, String k) {
        try {
            Long v = o.getLong(k);
            return v == null ? 0 : v;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
