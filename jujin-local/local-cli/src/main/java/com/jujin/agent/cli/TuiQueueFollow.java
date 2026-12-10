package com.jujin.agent.cli;

import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 队列跟随 —— /continue 之后重新订阅会话事件流，直到队列跑空。
 *
 * <p>从 {@link TuiMain} 抽出。它与 ask() 的流循环是两条路径：ask 手里有本次提交的
 * {@link TuiTurnStream.TurnGate}（"等这条 user 消息开闸"），而重启恢复/其他客户端排入队列时
 * 没有 gate，只能用 /status 的 lastSeq 当游标 —— 既不重放旧历史，也不漏掉随后写出的
 * queued user 消息。两条路径的差别与理由都写在这里，避免以后再被"统一"掉。
 */
final class TuiQueueFollow {

    private final TuiMain owner;

    TuiQueueFollow(TuiMain owner) {
        this.owner = owner;
    }

    void continueAndFollow(Terminal t, LineReader reader) {
        continueAndFollow(t, owner.sessionId(), reader);
    }

    void continueAndFollow(Terminal t, String sessionId, LineReader reader) {
        String sid = sessionId;
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        long startedAt = System.currentTimeMillis();
        TuiSessionController.QueueSnapshot before = owner.sessions().queueSnapshot(sid);
        int queued = owner.continueQueue(t, sid);
        if (queued < 0) return;
        owner.setCurrentSession(sid);
        t.writer().println("▶ 已继续发送（队列恢复）");
        t.writer().flush();

        boolean running = before != null && (before.running() || before.inflight() > 0);
        boolean hadQueued = (before != null && before.queued() > 0) || queued > 0;
        if (!running && !hadQueued) return;

        long after = before == null ? owner.eventCursor(sid) : before.lastSeq();
        if (before == null) {
            // 旧服务端没有 lastSeq：用 TUI 自己的游标；没有游标才从 0 回放并按时钟过滤。
            after = owner.eventCursor(sid);
        }
        followQueue(sid, after, startedAt, t, reader);
    }

    /**
     * 跟随队列的事件流，直到队列跑空。与 ask() 的区别：
     * 不按某条本地提交消息开闸，队列里的 user 消息由事件流自己给出。
     */
    private void followQueue(String sessionId, long after, long startedAt,
                             Terminal t, LineReader reader) {
        if (owner.streaming()) return;
        owner.streaming(true);
        t.writer().println("▶ 已重新订阅事件流，等待恢复的队列" +
            (after > 0 ? "（从 seq " + after + " 之后）" : "") +
            " —— Ctrl+C 停止");
        t.writer().flush();

        final var awaiting = new java.util.concurrent.atomic.AtomicReference<List<String>>(List.of());
        final var lastUser = new java.util.concurrent.atomic.AtomicReference<String>("");
        final var deltaTurn = new java.util.concurrent.atomic.AtomicReference<String>("");
        final var following = new AtomicBoolean(true);
        final var atLineStart = new AtomicBoolean(true);
        var prevAttrs = t.getAttributes();
        try { t.enterRawMode(); } catch (Exception ignored) { }

        Thread.ofVirtual().start(() -> {
            try {
                while (following.get()) {
                    int c = t.reader().read(200);
                    if (c == 3) {
                        following.set(false);
                        owner.interruptServer(t);
                        t.writer().println("\n⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                        t.writer().flush();
                        return;
                    }
                }
            } catch (Exception ignored) { }
        });

        var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
        var markdown = new MarkdownRenderer(mdWidth, TuiMain.ansiColors(t));
        try {
            var options = new SessionEventClient.Options(
                after, 2, 500,
                seq -> owner.noteEventSeq(sessionId, seq), () -> !following.get());
            owner.events().stream(owner.account(), sessionId, options, frame -> {
                // 旧服务端没有 lastSeq 时从 0 回放：跳过继续之前的历史。
                // 有 lastSeq 时服务端只给新事件，不做这个基于时钟的过滤。
                if (after == 0 && frame.at() > 0 && frame.at() < startedAt - 1000) return;

                if ("message".equals(frame.type())) {
                    String role = String.valueOf(frame.data().getOrDefault("role", ""));
                    String text = String.valueOf(frame.data().getOrDefault("text", ""));
                    if ("user".equals(role) && !text.isBlank()) {
                        lastUser.set(text);
                        if (!atLineStart.get()) t.writer().println();
                        t.writer().println("▸ " + text.strip());
                        atLineStart.set(true);
                        t.writer().flush();
                    }
                    if ("assistant".equals(role) && !text.isBlank()) {
                        String tid = String.valueOf(frame.data().getOrDefault("turnId", ""));
                        // 正常轮次有 model_delta；从运行中的其他客户端接管时可能错过
                        // 前面的 delta，此时用最终 message 兜底，避免只看到用户消息。
                        if (!tid.equals(deltaTurn.get())) {
                            if (!atLineStart.get()) t.writer().println();
                            t.writer().println("▸ " + text.strip());
                            atLineStart.set(true);
                            t.writer().flush();
                        }
                    }
                    return;
                }

                if ("turn_state".equals(frame.type())) {
                    String st = String.valueOf(frame.data().get("state"));
                    TuiMain.captureAwaiting(frame, awaiting);
                    if ("AWAITING_USER".equals(st)) {
                        following.set(false);
                    } else if ("IDLE".equals(st)) {
                        var q = owner.sessions().queueSnapshot(sessionId);
                        if (q == null || !q.hasWork()) following.set(false);
                    }
                }
                if ("finished".equals(frame.type())) {
                    // turn_state 应由 TurnRunner 随后写出；漏发时用状态接口兜底。
                    Thread.ofVirtual().start(() -> {
                        try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                        if (!following.get()) return;
                        var q = owner.sessions().queueSnapshot(sessionId);
                        if (q == null || !q.hasWork()) following.set(false);
                    });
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
            });
        } catch (Exception e) {
            if (following.get()) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                t.writer().println("✗ 队列事件流中断：" + why);
                t.writer().flush();
            }
        } finally {
            following.set(false);
            owner.streaming(false);
            try { t.setAttributes(prevAttrs); } catch (Exception ignored) { }
        }

        if (!awaiting.get().isEmpty()) {
            String msg = lastUser.get() == null || lastUser.get().isBlank()
                ? "（恢复排队任务）" : lastUser.get();
            owner.handleApprovals(msg, sessionId, t, reader, 0, awaiting.get());
        }
        owner.handlePendingQuestions(sessionId, t, reader);
    }
}
