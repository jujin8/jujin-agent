package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一轮对话的流式执行 —— 提交、订阅、开闸、渲染、排队接力。
 *
 * <p>从 {@link TuiMain} 抽出。这里有两个必须一起看的机制：
 * <ul>
 *   <li><b>{@link TurnGate}</b>：事件流会从 seq 0 回放，不能靠时间戳判断"这是不是新一轮"。
 *       等到本次提交的 user 消息出现、拿到 turnId 之后，才放行后续事件；</li>
 *   <li><b>排队接力</b>：流式期间提交的消息由服务端排队，客户端不能回到提示符，
 *       要在同一个 IDLE 边界取下一条 gate 继续渲染。</li>
 * </ul>
 * 键盘处理（Ctrl+C / Shift+Enter / 打字排队）也在这里：它只在 raw 模式的流式窗口里有效，
 * 和流的生命周期是同一条 —— 分开会让"谁负责恢复终端属性"变得说不清。
 */
final class TuiTurnStream {

    private final TuiMain owner;

    /** 流式期间由 TUI 自己提交、被服务端排队的消息（由 IDLE 边界逐个接力）。 */
    private final ConcurrentLinkedQueue<TurnGate> queuedTurns = new ConcurrentLinkedQueue<>();
    /**
     * 每次 ask 的流水号。
     *
     * <p>`finished` 的 3 秒兜底线程属于某一轮；如果下一轮已经开始，旧线程
     * 不能再调用 `owner.streaming(false)`，否则会把新一轮误停。
     */
    private final AtomicLong turnSequence = new AtomicLong();

    TuiTurnStream(TuiMain owner) {
        this.owner = owner;
    }

    /** 排队闸登记：流式期间提交的消息都在这里等自己的 IDLE 边界。 */
    void queueGate(TurnGate gate) {
        queuedTurns.add(gate);
    }

    void dropGate(TurnGate gate) {
        queuedTurns.remove(gate);
    }

    /** 切换会话时清空：旧队列不能带到新会话。 */
    void clearQueue() {
        queuedTurns.clear();
    }

    void ask(String message, Terminal t, LineReader reader) {
        ask(message, t, reader, 0);
    }

    /**
     * @param depth 连续处理审批批次的层数 —— 上限 2，防"模型反复要同一件事"时无限循环；
     *              审批恢复由服务端 resume 原 tool call，不重发原消息
     */
    void ask(String message, Terminal t, LineReader reader, int depth) {
        String sessionId;
        long submittedAt = System.currentTimeMillis();
        boolean queued = false;
        try {
            // hitl=true：告诉服务端"本客户端会处理审批"，服务端才把写操作改成 ASK。
            // 不传则保持全放行 —— 没有审批界面的客户端会被挂起在 AWAITING_USER，
            // 那是"看起来在工作、其实永远等下去"的最坏形态。
            var body = TuiMain.chatBody(message, owner.sessionId());
            var req = owner.request("/api/chat/async")
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 429) {
                // 429 = 连排队都不行了（队列满 / 并发满），与"会话忙"不同
                t.writer().println("⚠ 排队已满，稍后再试（或 /stop 停掉当前这一轮）");
                t.writer().flush();
                return;
            }
            if (resp.statusCode() / 100 != 2) {
                t.writer().println(submitFailureText(resp.statusCode(), resp.body(), owner.base()));
                t.writer().flush();
                return;
            }
            sessionId = TuiMain.extractSessionId(resp.body());
            owner.setCurrentSession(sessionId);
            if (sessionId == null) {
                t.writer().println("✗ 服务端没有返回 sessionId");
                t.writer().flush();
                return;
            }
            // 202 + queued：这一轮**还没开始**，排在前一轮后面。继续订阅事件流，
            // 但不能把回放的上一轮终态当成本轮结束 —— 由下面的 TurnGate
            // 等到本次提交的 user 消息出现，才开始渲染。
            var pos = TuiMain.queuedPosition(resp.body());
            if (pos != null) {
                // 排队不是结束：继续订阅同一条事件流，等自己的 user 消息出现再开始渲染。
                // 直接订阅会先回放上一轮的 IDLE，旧实现因此误以为“跑完了”而返回。
                queued = true;
                t.writer().println("📥 已排队（第 " + pos + " 位）—— 自动等待并订阅事件流；"
                    + "Ctrl+C 停止，/continue 恢复暂停的队列");
                t.writer().flush();
            }
        } catch (Exception e) {
            t.writer().println("✗ 提交失败：" + e.getMessage());
            t.writer().flush();
            return;
        }

        // 服务端在等批准哪个工具（空 = 这一轮不需要审批）
        final var awaiting = new java.util.concurrent.atomic.AtomicReference<java.util.List<String>>(
            java.util.List.of());
        // 事件流会回放旧轮：先等到**本次提交的 user 消息**出现，再从它的 turnId 认领
        // 后续事件；旧轮的 IDLE / finished 和同文本历史都不会再冒充本轮。
        // 流式期间又排进来的消息由 queuedTurns 逐个接力。
        final var gate = new java.util.concurrent.atomic.AtomicReference<>(
            new TurnGate(message, submittedAt));
        final boolean queuedWait = queued;
        final var streamEpoch = new java.util.concurrent.atomic.AtomicLong();
        final long turnToken = turnSequence.incrementAndGet();
        owner.streaming(true);
        // **必须显式进 raw 模式**：JLine 只在 readLine() 期间开 raw，
        // 而流式这一段不在 readLine 里 —— 终端回到规范+回显模式后，
        // 按键要等回车才回得来，ESC 序列（Shift+Enter / 方向键）也就无法识别。
        // （实测现象：流式中打的字被 tty 回显在输出里，却从未进入输入缓冲。）
        var prevAttrs = t.getAttributes();
        try { t.enterRawMode(); } catch (Exception ignored) { }
        // Ctrl+C 中断：单开一个线程等按键，收到就标记并断流
        // 流式期间的键盘：Ctrl+C 停 / 打字排队 / Enter 发送
        //
        // **实测踩到的缺陷**：旧实现只认 Ctrl+C，其余按键被读走丢弃（终端又是 raw 模式，
        // 于是打进去的字随机插进正在输出的一行里，消息本身还没发出去）。
        // 现在把按键收进一个输入缓冲，Enter 就提交 —— 服务端此时正忙，会直接进队列。
        var stopper = Thread.ofVirtual().start(() -> {
            var buffer = new StringBuilder();
            try {
                while (owner.streaming()) {
                    int c = t.reader().read(200);
                    if (c == 3) {                 // Ctrl+C
                        owner.streaming(false);
                        // **要真的告诉服务端停**：只断本地流的话，服务端那一轮还在跑，
                        // 而且现在会顺带暂停队列 —— 排队的消息不会自己动起来。
                        owner.interruptServer(t);
                        t.writer().println("\n⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                        t.writer().flush();
                        return;
                    }
                    if (c == 27) {                // ESC 序列：Shift+Enter 等
                        // **旧实现把 ESC 丢掉、后面的字符当正文塞进缓冲** —— 按一下方向键
                        // 就会在输入里多出 "[A"，或者把 Shift+Enter 变成 "[13;2u"。
                        // 现在整段吃掉：认出来的是 Shift+Enter，其余（方向键等）直接忽略。
                        if (owner.isShiftEnter(t)) {
                            var text = buffer.toString().strip();
                            buffer.setLength(0);
                            t.writer().println();
                            if (!text.isEmpty()) owner.steerServer(t, text);
                            t.writer().flush();
                        }
                        continue;
                    }
                    if (c == 13 || c == 10) {     // Enter → 提交（服务端忙 → 排队）
                        var text = buffer.toString().strip();
                        buffer.setLength(0);
                        t.writer().println();
                        if (TuiMain.busyInputKind(text) == TuiMain.BusyInput.COMMAND) {
                            // 忙时输入以 / 开头 → 当命令处理，**不能当消息发给模型**
                            // （实测：/stop 被当成普通文本排队，模型收到一句 "/stop"）
                            if (!owner.commandWhileBusy(t, text)) continue;
                        } else if (!text.isEmpty()) {
                            owner.submitWhileBusy(t, text);
                        }
                        t.writer().flush();
                        continue;
                    }
                    if (c == 127 || c == 8) {     // 退格
                        if (buffer.length() > 0) buffer.setLength(buffer.length() - 1);
                    } else if (c >= 32) {
                        buffer.append((char) c);
                    } else {
                        continue;
                    }
                    // 原地重绘输入行：流式输出会往同一行写，下次按键把它覆盖回来
                    t.writer().print("\r\u001b[K📥 排队输入：" + buffer);
                    t.writer().flush();
                }
            } catch (Exception ignored) { }
        });

        try {
            // 中断走 Options.stop（而不是回调抛异常）：抛异常会被重连逻辑当成网络故障去重试
            // stop 的语义是"**该停了吗**"——传 streaming::get 会在开始就立刻返回（踩过）
            // 从上次消费到的 seq 续传；TUI 不展示历史，没必要每次从 0 重放整段。
            // 若游标落后（别的客户端/进程写入），服务端会补发；gate 仍会跳过旧轮。
            var options = new SessionEventClient.Options(
                owner.eventCursor(sessionId), 2, 500,
                seq -> owner.noteEventSeq(sessionId, seq), () -> !owner.streaming());
            var atLineStart = new AtomicBoolean(true);
            // Markdown 渲染：**按整行**渲染，不逐 token —— 增量会切在 `**` 中间、
            // 表格要等整块才知道列宽。ANSI 只在真终端里开（重定向到文件时不能混转义序列）。
            var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
            var markdown = new MarkdownRenderer(mdWidth, TuiMain.ansiColors(t));
            owner.events().stream(owner.account(), sessionId, options, frame -> {
                // 当前轮还没结束时，排队消息的 user 事件可能已经先出现（竞态/steer），
                // 先标记它已开始，轮到它时不必再等一份已经消费掉的回放。
                markQueuedFrame(frame);
                var currentGate = gate.get();
                if (currentGate != null) {
                    boolean wasActive = currentGate.active();
                    if (!wasActive) {
                        // 前一轮在排队消息开始前挂起了审批：不能再等自己的 user 消息，
                        // 否则 TUI 会占着输入区，用户永远没机会批准。收口后走统一审批流程。
                        //
                        // **只认提交之后的审批事件**：事件流从 seq 0 回放，历史里可能
                        // 有很多旧的 AWAITING_USER；拿它们提前收口会让 TUI 去查一个
                        // 已不存在的 pending，随后本轮真正需要批准时反而错过。
                        if (stopsForApprovalBeforeStart(currentGate, frame)) {
                            TuiMain.captureAwaiting(frame, awaiting);
                            owner.streaming(false);
                            return;
                        }
                    }
                    // **开闸后仍要逐帧过滤**：服务端回放历史时可能插入稍后产生的
                    // 直播事件（旧历史跟在新的 user 消息后面到达）；只按"已开闸"
                    // 放行，会把旧回答/旧 finished 渲染成本轮结果。
                    if (!currentGate.accept(frame)) return;   // 旧轮事件：不渲染、也不收工
                    if (queuedWait && !wasActive && currentGate.active()) {
                        t.writer().println("▶ 已轮到排队消息，开始执行");
                        t.writer().flush();
                    }
                }
                // 挂起态要捞出来：turn_state 本身不渲染（内部状态机），但它是
                // "有待批准的工具"的唯一来源 —— 错过它就等于让用户干等。
                //
                // **不能拿 finished 当结束信号**：事件顺序是 AgentLoop 先发 finished，
                // TurnRunner 之后才写 turn_state（IDLE / AWAITING_USER）——
                // 一看到 finished 就断开，正好把挂起信息漏在流里（实测踩到：
                // 审批闸拦下了工具，TUI 却直接回到提示符，用户根本没有机会点允许）。
                if ("turn_state".equals(frame.type())) {
                    String st = String.valueOf(frame.data().get("state"));
                    TuiMain.captureAwaiting(frame, awaiting);
                    // IDLE 时先看 TUI 自己还有没有排队消息：有就接力等下一轮；
                    // 没有才真正收工。AWAITING_USER 必须停，交给审批处理。
                    if ("IDLE".equals(st)) {
                        var next = queuedTurns.poll();
                        if (next != null) {
                            gate.set(next);
                            streamEpoch.incrementAndGet();
                            t.writer().println(next.active()
                                ? "▶ 下一轮排队消息已开始"
                                : "📥 下一轮排队消息已开始等待");
                            t.writer().flush();
                        } else {
                            owner.streaming(false);
                        }
                    } else if ("AWAITING_USER".equals(st)) {
                        owner.streaming(false);
                    }
                }
                // finished 只作为**兜底**：等 3 秒仍没等到 turn_state 就收工，
                // 避免任何一条路径漏发状态事件时把界面挂死。
                // 但要带轮次代数：接力到下一轮后，上一轮的兜底不能把下一轮停掉。
                if ("finished".equals(frame.type())) {
                    long epoch = streamEpoch.get();
                    Thread.ofVirtual().start(() -> {
                        try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                        // 只停**同一 ask、同一接力轮**；下一轮 ask 开始后旧兜底必须失效。
                        if (turnSequence.get() == turnToken && streamEpoch.get() == epoch) {
                            owner.streaming(false);
                        }
                    });
                }
                // 正文作废（缺证据补工具后重写）：终端里已打印的文字擦不掉，
                // 明确标一行分隔，避免上面那段旧结论被当成最终答案。
                if ("answer_retracted".equals(frame.type())) {
                    for (var l : markdown.flush()) TuiMain.printRendered(t, l, atLineStart);
                    if (!atLineStart.get()) t.writer().println();
                    t.writer().println("…（系统校验：上一段回答缺少本轮工具证据，正在重写）");
                    t.writer().flush();
                    atLineStart.set(true);
                    return;
                }
                // 正文走 Markdown 渲染器（按行输出）；其它事件仍由 TuiRenderer 处理
                if ("model_delta".equals(frame.type())) {
                    Object raw = frame.data() == null ? null : frame.data().get("text");
                    for (var l : markdown.feed(raw == null ? "" : String.valueOf(raw))) {
                        TuiMain.printRendered(t, l, atLineStart);
                    }
                    t.writer().flush();
                    return;
                }
                // 一轮结束/挂起：把半行和还没输出的表格块吐完（否则它们永远不显示）
                if ("finished".equals(frame.type()) || "turn_state".equals(frame.type())) {
                    for (var l : markdown.flush()) TuiMain.printRendered(t, l, atLineStart);
                    t.writer().flush();
                }
                if ("message".equals(frame.type())) return;   // 正文已由 delta 渲染过，别打两遍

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
            if (owner.streaming()) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                t.writer().println("✗ 事件流中断：" + why
                    + "（服务端还在跑的话，结果仍会写进会话历史）");
                t.writer().flush();
            }
        } finally {
            owner.streaming(false);
            // 恢复规范模式：下一步 readLine() 需要它（否则回显/行编辑全乱）
            try { t.setAttributes(prevAttrs); } catch (Exception ignored) { }
        }

        // ── 人在环：HITL pending → 按 callId 决策，服务端 resume 原 tool call，不重发原消息 ──
        if (!awaiting.get().isEmpty()) {
            owner.handleApprovals(message, sessionId, t, reader, depth, awaiting.get());
        }
        // 独立问题不属于审批，也不阻塞 turn；流结束后单独捞 pending 并允许回答。
        owner.handlePendingQuestions(sessionId, t, reader);
    }

    private void markQueuedFrame(SessionEventClient.Frame frame) {
        if (frame == null || !"message".equals(frame.type())) return;
        for (var pending : queuedTurns) {
            if (pending.matches(frame)) {
                pending.markActive(frame);
                return;
            }
        }
    }

    /**
     * 一轮事件的开闸与归属。
     *
     * <p>事件流从 seq 0 回放，客户端不能用"时间戳大于提交时刻"判断新一轮：
     * 迟到的旧轮终态可能恰好落在后面。这里等到本次提交的 user 消息出现，
     * 从它的 data 里拿到 turnId；之后只放行同 turnId 的事件。
     * 老数据/轮次外事件没有 turnId 时保持兼容，不丢。
     */
    static final class TurnGate {
        private final String message;
        private final long queuedAt;
        private boolean active;
        private String turnId = "";
        /** 开闸帧的 seq；无 turnId 的帧还必须不早于它。 */
        private long startSeq = -1;

        TurnGate(String message, long queuedAt) {
            this.message = message == null ? "" : message;
            this.queuedAt = queuedAt;
        }

        boolean active() {
            return active;
        }

        /** @return true = 该帧属于本轮（或已经开闸），可以交给渲染器 */
        boolean accept(SessionEventClient.Frame frame) {
            if (!active) {
                if (!matches(frame)) return false;
                active = true;
                turnId = turnIdOf(frame);
                startSeq = frame == null ? -1 : frame.seq();
                return true;
            }
            return sameTurn(frame);
        }

        /** 事件是否正是这条排队消息的 user 记录（不改变开闸状态）。 */
        boolean matches(SessionEventClient.Frame frame) {
            return isOwnUserMessage(frame);
        }

        /**
         * 该帧是否发生在本次提交之后（或没有时间戳）。
         *
         * <p>回放从 seq 0 开始，旧历史里也可能有 AWAITING_USER；只有提交之后的
         * 挂起才可能是“排在当前消息前面的那一轮”，旧的必须忽略。
         */
        boolean sinceSubmit(SessionEventClient.Frame frame) {
            return frame == null || frame.at() <= 0 || frame.at() >= queuedAt - 500;
        }

        /** 已经在流里见过这条 user 记录时，轮到该 gate 就直接进入渲染。 */
        void markActive(SessionEventClient.Frame frame) {
            active = true;
            turnId = turnIdOf(frame);
            startSeq = frame == null ? -1 : frame.seq();
        }

        private boolean sameTurn(SessionEventClient.Frame frame) {
            if (turnId.isBlank() || frame == null || frame.data() == null) return true;
            String other = turnIdOf(frame);
            if (other.isBlank()) {
                // 旧数据/轮次外事件可能没有 turnId。开闸后只接受提交之后、且 seq
                // 不早于开闸帧的事件：断线/并发回放会把旧正文、旧 finished 插到后面，
                // 不能只靠时间戳（老事件可能没有 at）。
                return sinceSubmit(frame) && frame.seq() >= startSeq;
            }
            return turnId.equals(other);
        }

        private boolean isOwnUserMessage(SessionEventClient.Frame frame) {
            if (frame == null || !"message".equals(frame.type()) || frame.data() == null) {
                return false;
            }
            if (!"user".equals(String.valueOf(frame.data().get("role")))) return false;
            if (!message.equals(String.valueOf(frame.data().get("text")))) return false;
            // 旧历史里可能有一模一样的文本；用入队时间做下界（留 500ms 时钟偏差）。
            return frame.at() <= 0 || frame.at() >= queuedAt - 500;
        }

        private static String turnIdOf(SessionEventClient.Frame frame) {
            if (frame == null || frame.data() == null) return "";
            Object raw = frame.data().get("turnId");
            return raw == null ? "" : String.valueOf(raw);
        }
    }

    /** 开闸前是否该因“上一轮审批”提前收口；历史回放里的旧 AWAITING_USER 不算。 */
    static boolean stopsForApprovalBeforeStart(TurnGate gate, SessionEventClient.Frame frame) {
        return gate != null && !gate.active()
            && TuiMain.isAwaitingUser(frame) && gate.sinceSubmit(frame);
    }

    /**
     * 提交失败的可操作文案。
     *
     * <p>409 不是网络错误：服务端此时有未处理的工具审批，继续重发只会重复建轮。
     * 这里必须把后端的 {@code reason} 翻出来，并指向 /approvals。
     */
    static String submitFailureText(int code, String body, String base) {
        String help = jsonField(body, "help");
        String error = jsonField(body, "error");
        if (code == 503) {
            var sb = new StringBuilder("✗ 模型未配置")
                .append(error == null ? "" : "：" + error);
            if (help != null) sb.append('\n').append("  ").append(help);
            sb.append("\n  输入 /setup 完成首次配置（Web: ").append(base).append("/setup）");
            return sb.toString();
        }
        if (code == 401) {
            return "✗ 模型认证失败 —— 输入 /setup 检查 API Key";
        }
        if (code == 409) {
            String reason = jsonField(body, "reason");
            String detail = reason != null ? reason : error;
            return "✗ 有工具审批待处理"
                + (detail == null ? "" : "：" + detail)
                + "\n  请先输入 /approvals 查看并处理（或 /approve、/deny）；"
                + "本条消息未提交，处理完再发送。";
        }
        return "✗ 提交失败：HTTP " + code + (error == null ? "" : " · " + error);
    }

    private static String jsonField(String body, String key) {
        if (body == null || body.isBlank()) return null;
        try {
            String v = JsonUtils.parseObject(body).getString(key);
            return v == null || v.isBlank() ? null : v;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
