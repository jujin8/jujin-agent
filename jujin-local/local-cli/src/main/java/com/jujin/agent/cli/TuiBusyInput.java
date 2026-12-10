package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 流式期间的输入处理 —— 停止、继续、插话（steer）与排队提交。
 *
 * <p>从 {@link TuiMain} 抽出。这一组操作共享一条判断：<b>服务端此刻正忙</b>，
 * 客户端不能自己决定"发还是排队"（那是服务端的判定），只能按返回的
 * mode/排队位给出可读反馈。停止与继续则分别对应"暂停队列"与"恢复队列"。
 *
 * <p>/steer 与 Shift+Enter 的区别写在方法注释里：前者是兜底入口
 * （老终端分不出 Shift+Enter），语义相同，都是"这一轮就考虑进去"。
 */
final class TuiBusyInput {

    private final TuiMain owner;

    TuiBusyInput(TuiMain owner) {
        this.owner = owner;
    }

    boolean commandWhileBusy(Terminal t, String line) {
        var cmd = line.strip().split("\\s+")[0];
        switch (cmd) {
            case "/stop" -> {
                interruptServer(t);
                t.writer().println("⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                t.writer().flush();
                return true;
            }
            case "/steer" -> {
                // 老终端里 Shift+Enter 和 Enter 发的是同一个字节，这条是那些环境的兜底入口
                var text = line.strip().substring("/steer".length()).strip();
                if (text.isEmpty()) {
                    t.writer().println("用法：/steer 补充的内容");
                } else {
                    steerServer(t, text);
                }
                t.writer().flush();
                return true;
            }
            case "/continue" -> {
                if (continueQueue(t) >= 0) {
                    t.writer().println("▶ 已继续发送（队列恢复）");
                    t.writer().flush();
                }
                return true;
            }
            default -> {
                t.writer().println("忙时只支持 /stop、/continue、/steer（其余命令等这一轮结束）");
                t.writer().flush();
                return true;
            }
        }
    }

    /**
     * 读掉一个 ESC 序列，判断是不是 Shift+Enter。
     *
     * <p>终端差异（都实测过才知道要认两种）：kitty / iTerm2「Report modify keys」/
     * WezTerm / Ghostty 发 {@code CSI 13;2u}；xterm 的 modifyOtherKeys=2 发
     * {@code CSI 27;2;13~}。**老终端根本分不出来**（和 Enter 一模一样）——
     * 那种情况用 {@code /steer 内容} 兜底。
     */
    boolean isShiftEnter(Terminal t) throws Exception {
        var seq = new StringBuilder();
        int c;
        while ((c = t.reader().read(30)) != -1 && seq.length() < 16) {
            seq.append((char) c);
            if (seq.length() >= 2 && (seq.charAt(seq.length() - 1) == 'u'
                    || seq.charAt(seq.length() - 1) == '~')) break;
        }
        return shiftEnterSequence(seq.toString());
    }

    /**
     * ESC 之后的字节是否构成 Shift+Enter。
     *
     * <p>只认两种已知写法：{@code [13;2u}（kitty / iTerm2 / WezTerm / Ghostty）
     * 与 {@code [27;2;13~}（xterm modifyOtherKeys=2）。**不做模糊匹配** ——
     * 认错一个序列的后果是"按方向键把消息发出去了"。
     */
    static boolean shiftEnterSequence(String afterEsc) {
        return "[13;2u".equals(afterEsc) || "[27;2;13~".equals(afterEsc);
    }

    /**
     * 流式期间**补充一句**（不打断本轮，模型下一次思考时带上）。
     *
     * <p>与 {@link #submitWhileBusy} 的区别是语义：排队是"下一轮再做"，
     * 插话是"这一轮就考虑进去"。失败自动回落到排队（服务端返回 {@code queued}）。
     */
    void steerServer(Terminal t, String message) {
        var sid = owner.sessionId();
        if (sid == null) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        try {
            var body = "{\"message\":\"" + owner.esc(message) + "\",\"hitl\":true}";
            var req = owner.request("/api/sessions/" + owner.encode(sid) + "/steer")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            var out = resp.body() == null ? "" : resp.body();
            if (out.contains("\"mode\":\"steered\"")) {
                t.writer().println("↩ 已补充到本轮（模型下一次思考时生效）");
            } else if (out.contains("\"mode\":\"queued\"")) {
                t.writer().println("📥 本轮放不下了，已转为排队");
            } else if (out.contains("\"mode\":\"turn\"")) {
                t.writer().println("✓ 这一轮刚好结束，已作为新一轮发送");
            } else if (resp.statusCode() == 429) {
                t.writer().println("⚠ 补充没送达（排队已满）—— 请重新发送");
            } else {
                t.writer().println("✗ 补充失败：HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            t.writer().println("✗ 补充失败：" + e.getMessage());
        }
    }

    /**
     * 流式期间提交一条消息 —— 服务端此刻正忙，会把它排进队列。
     *
     * <p>用与正常发送相同的端点：客户端不需要区分"空闲发送"和"忙时排队"，
     * 那本来就是服务端的判定。
     */
    void submitWhileBusy(Terminal t, String message) {
        // 先登记再做请求：服务端可能在这条请求返回前就把事件推过来。
        var gate = new TuiTurnStream.TurnGate(message, System.currentTimeMillis());
        owner.queueGate(gate);
        try {
            var body = TuiMain.chatBody(message, owner.sessionId());
            var req = owner.request("/api/chat/async")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            var pos = TuiMain.queuedPosition(resp.body());
            if (pos != null) {
                t.writer().println("📥 已排队（第 " + pos + " 位）—— 本轮结束后自动继续显示");
            } else if (resp.statusCode() == 429) {
                owner.dropGate(gate);
                t.writer().println("⚠ 排队已满，这条没发出去");
            } else if (resp.statusCode() / 100 != 2) {
                owner.dropGate(gate);
                t.writer().println(TuiTurnStream.submitFailureText(
                    resp.statusCode(), resp.body(), owner.base()));
            } else {
                // 竞态下服务端可能已经把它当成新一轮开始；保留 gate 等事件。
                t.writer().println("✓ 已提交");
            }
        } catch (Exception e) {
            owner.dropGate(gate);
            t.writer().println("✗ 提交失败：" + e.getMessage());
        }
    }

    /** 通知服务端停止当前这一轮（会同时暂停队列）。 */
    boolean interruptServer(Terminal t) {
        var sid = owner.sessionId();
        if (sid == null) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return false;
        }
        return owner.post(t, "/api/sessions/" + owner.encode(sid) + "/interrupt");
    }

    /** 继续发送（解除暂停）。返回队列入队数；失败返回 -1。 */
    int continueQueue(Terminal t) {
        return continueQueue(t, owner.sessionId());
    }

    int continueQueue(Terminal t, String sessionId) {
        var sid = sessionId;
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return -1;
        }
        try {
            var req = owner.request("/api/sessions/" + owner.encode(sid) + "/continue")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 请求失败：HTTP " + resp.statusCode()
                    + " " + (resp.body() == null ? "" : resp.body()));
                t.writer().flush();
                return -1;
            }
            var root = JsonUtils.parseObject(resp.body());
            Long n = root == null ? null : root.getLong("queued");
            return n == null ? 0 : n.intValue();
        } catch (Exception e) {
            t.writer().println("✗ 请求失败：" + e.getMessage());
            t.writer().flush();
            return -1;
        }
    }
}
