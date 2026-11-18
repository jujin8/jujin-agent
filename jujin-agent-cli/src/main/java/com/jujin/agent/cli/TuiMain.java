package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * **jujin-agent TUI（M1）** —— 终端里的操作台。
 *
 * <h2>刻意简单</h2>
 * 不做备用屏、不做滚动区、不做固定输入框（见设计方案 §"关于输入区是否固定"）：
 * 输入只在 IDLE 出现，天然在光标处；流式期间输入本就锁着，显示输入框反而骗人。
 * 于是这里是"打印 + 读一行"的循环，与 `psql`/`node` 同构，原生 scrollback 完整可用。
 *
 * <h2>与 Web 的关系</h2>
 * 独立进程：HTTP 提交（`POST /api/chat/async`）+ SSE 订阅（`/api/sessions/{id}/events`），
 * 复用 {@link SessionEventClient}。**与 Web UI 共用同一后端与同一条事件流**，
 * 不内嵌同进程 —— 内嵌会让事件流分叉。
 *
 * <h2>用法</h2>
 * <pre>
 *   java -cp ... com.jujin.agent.cli.TuiMain [--base http://127.0.0.1:8080] [--account local] [--session main]
 * </pre>
 * 命令：`/quit` `/help` `/clear` `/report` `/backfill` 等；其余内容作为对话提交。
 */
public final class TuiMain {

    private final String base;
    private final String account;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();
    /** SSE 客户端要用**同一个 base**：默认构造落在 8080，而 TUI 可能连 18099（踩过）。 */
    private final SessionEventClient events;
    private final TuiCompleter completer = new TuiCompleter();
    private final AtomicBoolean streaming = new AtomicBoolean(false);
    /** 当前会话 id —— /stop、/continue 与 Ctrl+C 都要用它，而它们不在 ask() 的作用域里。 */
    private volatile String currentSession;
    /**
     * 流式期间由 TUI 自己提交、被服务端排队的消息。当前这一轮结束后不回到提示符，
     * 继续沿同一条事件流等这些消息各自开始；否则第二条消息的结果永远不会出现在 TUI。
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<TurnGate> queuedTurns =
        new java.util.concurrent.ConcurrentLinkedQueue<>();

    TuiMain(String base, String account) {
        this(base, account, "main");
    }

    TuiMain(String base, String account, String session) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.account = account;
        this.currentSession = validSessionId(session) ? session : "main";
        this.events = new SessionEventClient(this.base);
        this.completer.addSession(this.currentSession);
    }

    /** 当前会话（测试/状态栏用）。 */
    String sessionId() {
        return currentSession;
    }

    /** 补全缓存（测试用）。 */
    TuiCompleter completer() {
        return completer;
    }

    /** 会话 id 的 wire 规则与服务端一致：字母、数字、点、下划线、短横线，1–64。 */
    static boolean validSessionId(String id) {
        return id != null && id.matches("[A-Za-z0-9._-]{1,64}");
    }

    /** `/new` 的本地 id；会话在第一条消息落盘前不需要服务端先建记录。 */
    static String newSessionId() {
        String ts = java.time.LocalDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        return "tui-" + ts + "-" + java.util.UUID.randomUUID().toString().substring(0, 4);
    }

    public static void main(String[] args) throws Exception {
        // TUI_API_URL 带 /api 前缀；TUI 的 base 是服务根。
        String base = CliConfig.apiBase().replace("/api", "");
        // 与 com.jujin.agent.storage.AccountContext.LOCAL_ID 一致：cli 只依赖 freeway-commons，
        // 不依赖 data，故此处只能是字面量。
        String account = "local";
        String session = "main";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base" -> base = args[++i];
                case "--account" -> account = args[++i];
                case "--session" -> {
                    session = args[++i];
                    if (!validSessionId(session)) {
                        System.out.println("✗ 非法会话 id：" + session
                            + "（只允许字母、数字、点、下划线、短横线，最长 64）");
                        return;
                    }
                }
                case "--help", "-h" -> {
                    System.out.println("用法: tui [--base http://127.0.0.1:8080] "
                        + "[--account local] [--session main]\n"
                        + "所有请求（对话/SSE/审批/报告）都按 --account 选择本地账户；"
                        + "--session 选择初始会话。");
                    return;
                }
                default -> { }
            }
        }
        new TuiMain(base, account, session).run();
    }

    void run() throws Exception {
        if (!healthy()) {
            System.out.println("✗ 连不上 " + base + " —— 先启动 agent（或跑一次 bootstrap）");
            System.out.println("  启动后重试：jujin-agent tui --base " + base);
            return;
        }
        // 动态 id 缓存放后台刷新：/api/sessions 慢不能拖住第一个提示符。
        Thread.ofVirtual().name("tui-completion-refresh").start(this::refreshCompletionIds);
        try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
            LineReader reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_FILE, historyFile())
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .completer(completer)
                .build();

            printStatus(terminal);
            printPendingOnStart(terminal);
            while (true) {
                String line;
                try {
                    line = reader.readLine("> ").strip();
                } catch (UserInterruptException e) {
                    continue;                       // Ctrl+C 在输入行 = 清空当前行
                } catch (EndOfFileException e) {
                    return;                          // Ctrl+D = 退出
                }
                if (line.isEmpty()) continue;
                if (line.startsWith("/")) {
                    if (!command(line, terminal, reader)) return;
                } else {
                    ask(line, terminal, reader);
                }
                printStatus(terminal);
            }
        }
    }

    // ── 命令 ────────────────────────────────────────────────

    /** @return false = 退出 */
    /** 一行渲染结果：保证从行首开始写（半行状态由调用方维护）。 */
    private static void printRendered(Terminal t, String text, AtomicBoolean atLineStart) {
        if (!atLineStart.get()) t.writer().println();
        t.writer().println(text);
        atLineStart.set(true);
    }

    /**
     * 终端是否支持 ANSI 颜色。
     *
     * <p>三条否决：`TERM=dumb`、非 TTY（输出被重定向）、以及 {@code NO_COLOR}（用户显式要求）。
     * 后两条尤其重要：输出进文件时混进转义序列就是脏数据，而且没法 grep。
     */
    private static boolean ansiColors(Terminal t) {
        if (System.getenv("NO_COLOR") != null) return false;
        if ("dumb".equalsIgnoreCase(t.getType())) return false;
        return t.getType() != null && !t.getType().startsWith("dumb");
    }

    /** 包内可见：命令分发层要能被无 TTY 回归测试直接调用。 */
    boolean command(String line, Terminal t, LineReader reader) {
        String[] p = line.split("\\s+", 2);
        switch (p[0]) {
            case "/quit", "/exit", "/q" -> {
                return false;
            }
            case "/help", "/?" -> {
                t.writer().println("""
                    命令：
                      /quit            退出（或 Ctrl+D）
                      /clear           清屏（不切换/清空服务端会话）
                      /sessions        会话列表
                      /approvals [id]  查看待审批批次
                      /approvals approve|deny [callId|all]  直接决策/全部
                      /approvals approve-all  一次批准全部待定调用
                      /approve [callId|all]  批准（无参数=全部）
                      /questions [id]  查看待答问题
                      /questions answer <id> <内容> | withdraw <id>
                      /use <id>        切换当前会话
                      /new [id]        新建本地会话（下一条消息落盘）
                      /brief           今日收盘简报（走对话，工具取数）
                      /diag <代码> [light|full|agent]  诊断（默认 light；full 含辩论；agent 由 PM 自主问）
                      /bt [策略] [起] [止]  回测 + 进度；/bt cancel <runId> 取消
                      /stop            停止当前这一轮（并暂停队列）
                      /continue [id]   继续发送并重新订阅队列（默认当前会话）
                      /report [source] 准确率报告（diagnosis 默认 / backtest）
                      /backfill        回填到期决策（执行前确认）
                      /calibrate [source] 刷新校准（只读重算）
                      /export [source] 导出准确率报告（Markdown 文件）
                      /audit [origin] [status] [limit] [offset] 命令审计（可翻页）
                      /model           LLM 用量与缓存命中
                      /data            渠道限流与压力
                      /status [id]     会话状态（默认当前会话）
                      /history [id]    对话历史、turnId 与回退点
                      /run <id>        查看长任务（deep_diagnosis full）
                      /run-cancel <id>  取消长任务
                      /watch           事件盯盘快照
                      /rewind <turnId> [原因] 回退对话上下文（执行前确认）
                      /sched [resume|pause|run|runs <id>] 定时任务列表/恢复/暂停/运行/历史
                      /help            本帮助
                    其余输入直接作为对话提交；流式输出期间 Ctrl+C 可中断。""");
                t.writer().flush();
            }
            case "/clear" -> {
                t.writer().print("\u001b[2J\u001b[H");
                t.writer().flush();
            }
            case "/brief" -> ask("出一份今天的收盘简报（用 get_daily_briefing，别自己编数字）", t, reader);
            case "/diag" -> diagnose(p.length > 1 ? p[1].strip() : "", t);
            case "/bt" -> backtest(p.length > 1 ? p[1].strip() : "", t);
            case "/stop" -> {
                if (interruptServer(t)) {
                    t.writer().println("⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                }
                t.writer().flush();
            }
            case "/continue" -> continueAndFollow(t,
                p.length > 1 ? p[1].strip() : currentSession, reader);
            case "/report", "/accuracy" -> printAccuracy(t,
                p.length > 1 ? p[1].strip() : null);
            case "/backfill" -> runBackfill(t, reader);
            case "/calibrate" -> runCalibration(t, p.length > 1 ? p[1].strip() : null);
            case "/export" -> exportAccuracyReport(t, p.length > 1 ? p[1].strip() : null);
            case "/audit" -> printAudit(t, p.length > 1 ? p[1].strip() : null);
            case "/model" -> printLlm(t);
            case "/data" -> printDataCoverage(t);
            case "/sessions" -> printSessions(t);
            case "/approvals" -> approvalsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/approve" -> approveCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/deny" -> denyCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/questions" -> questionsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/use" -> useSession(t, p.length > 1 ? p[1].strip() : "");
            case "/new" -> newSession(t, p.length > 1 ? p[1].strip() : "");
            case "/status" -> printSessionStatus(t, p.length > 1 ? p[1].strip() : currentSession);
            case "/history" -> printHistory(t, p.length > 1 ? p[1].strip() : currentSession);
            case "/run" -> runCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/run-cancel" -> cancelRun(t, p.length > 1 ? p[1].strip() : "");
            case "/watch" -> printWatch(t);
            case "/rewind" -> rewind(t, p.length > 1 ? p[1].strip() : "", reader);
            case "/sched" -> {
                String arg = p.length > 1 ? p[1].strip() : "";
                if (arg.equals("resume") || arg.startsWith("resume ")) {
                    resumeSchedule(t, arg.equals("resume") ? ""
                        : arg.substring("resume ".length()).strip());
                } else if (arg.equals("runs") || arg.startsWith("runs ")) {
                    printScheduleRuns(t, arg.equals("runs") ? ""
                        : arg.substring("runs ".length()).strip());
                } else if (arg.equals("pause") || arg.startsWith("pause ")) {
                    pauseSchedule(t, arg.equals("pause") ? ""
                        : arg.substring("pause ".length()).strip());
                } else if (arg.equals("run") || arg.startsWith("run ")) {
                    runSchedule(t, arg.equals("run") ? ""
                        : arg.substring("run ".length()).strip());
                } else {
                    printSchedules(t);
                }
            }
            default -> {
                t.writer().println("未知命令 " + p[0] + "（/help 看列表）");
                t.writer().flush();
            }
        }
        return true;
    }

    // ── 对话 ────────────────────────────────────────────────

    /** 对话提交体：会话 id 是请求的一部分，不能只靠服务端默认 main。 */
    static String chatBody(String message, String session) {
        return "{\"message\":\"" + esc(message) + "\",\"hitl\":true"
            + (session == null || session.isBlank()
                ? "" : ",\"sessionId\":\"" + esc(session) + "\"")
            + "}";
    }

    private void ask(String message, Terminal t, LineReader reader) {
        ask(message, t, reader, 0);
    }

    /**
     * @param depth 审批通过后自动重发的层数 —— 上限 2，防"模型反复要同一件事"时无限循环
     */
    private void ask(String message, Terminal t, LineReader reader, int depth) {
        String sessionId;
        long submittedAt = System.currentTimeMillis();
        boolean queued = false;
        try {
            // hitl=true：告诉服务端"本客户端会处理审批"，服务端才把写操作改成 ASK。
            // 不传则保持全放行 —— 没有审批界面的客户端会被挂起在 AWAITING_USER，
            // 那是"看起来在工作、其实永远等下去"的最坏形态。
            var body = chatBody(message, currentSession);
            var req = request("/api/chat/async")
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 429) {
                // 429 = 连排队都不行了（队列满 / 并发满），与"会话忙"不同
                t.writer().println("⚠ 排队已满，稍后再试（或 /stop 停掉当前这一轮）");
                t.writer().flush();
                return;
            }
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 提交失败：HTTP " + resp.statusCode());
                t.writer().flush();
                return;
            }
            sessionId = extractSessionId(resp.body());
            currentSession = sessionId;
            if (sessionId == null) {
                t.writer().println("✗ 服务端没有返回 sessionId");
                t.writer().flush();
                return;
            }
            // 202 + queued：这一轮**还没开始**，排在前一轮后面。继续订阅事件流，
            // 但不能把回放的上一轮终态当成本轮结束 —— 由下面的 TurnGate
            // 等到本次提交的 user 消息出现，才开始渲染。
            var pos = queuedPosition(resp.body());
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
        streaming.set(true);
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
                while (streaming.get()) {
                    int c = t.reader().read(200);
                    if (c == 3) {                 // Ctrl+C
                        streaming.set(false);
                        // **要真的告诉服务端停**：只断本地流的话，服务端那一轮还在跑，
                        // 而且现在会顺带暂停队列 —— 排队的消息不会自己动起来。
                        interruptServer(t);
                        t.writer().println("\n⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                        t.writer().flush();
                        return;
                    }
                    if (c == 27) {                // ESC 序列：Shift+Enter 等
                        // **旧实现把 ESC 丢掉、后面的字符当正文塞进缓冲** —— 按一下方向键
                        // 就会在输入里多出 "[A"，或者把 Shift+Enter 变成 "[13;2u"。
                        // 现在整段吃掉：认出来的是 Shift+Enter，其余（方向键等）直接忽略。
                        if (isShiftEnter(t)) {
                            var text = buffer.toString().strip();
                            buffer.setLength(0);
                            t.writer().println();
                            if (!text.isEmpty()) steerServer(t, text);
                            t.writer().flush();
                        }
                        continue;
                    }
                    if (c == 13 || c == 10) {     // Enter → 提交（服务端忙 → 排队）
                        var text = buffer.toString().strip();
                        buffer.setLength(0);
                        t.writer().println();
                        if (busyInputKind(text) == BusyInput.COMMAND) {
                            // 忙时输入以 / 开头 → 当命令处理，**不能当消息发给模型**
                            // （实测：/stop 被当成普通文本排队，模型收到一句 "/stop"）
                            if (!commandWhileBusy(t, text)) continue;
                        } else if (!text.isEmpty()) {
                            submitWhileBusy(t, text);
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
            var options = new SessionEventClient.Options(
                0, 2, 500, seq -> { }, () -> !streaming.get());
            var atLineStart = new AtomicBoolean(true);
            // Markdown 渲染：**按整行**渲染，不逐 token —— 增量会切在 `**` 中间、
            // 表格要等整块才知道列宽。ANSI 只在真终端里开（重定向到文件时不能混转义序列）。
            var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
            var markdown = new MarkdownRenderer(mdWidth, ansiColors(t));
            events.stream(account, sessionId, options, frame -> {
                // 当前轮还没结束时，排队消息的 user 事件可能已经先出现（竞态/steer），
                // 先标记它已开始，轮到它时不必再等一份已经消费掉的回放。
                markQueuedFrame(frame);
                var currentGate = gate.get();
                if (currentGate != null && !currentGate.active()) {
                    // 前一轮在排队消息开始前挂起了审批：不能再等自己的 user 消息，
                    // 否则 TUI 会占着输入区，用户永远没机会批准。收口后走统一审批流程。
                    if (isAwaitingUser(frame)) {
                        captureAwaiting(frame, awaiting);
                        streaming.set(false);
                        return;
                    }
                    if (!currentGate.accept(frame)) return;   // 旧轮事件：不渲染、也不收工
                    if (queuedWait) {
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
                    captureAwaiting(frame, awaiting);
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
                            streaming.set(false);
                        }
                    } else if ("AWAITING_USER".equals(st)) {
                        streaming.set(false);
                    }
                }
                // finished 只作为**兜底**：等 3 秒仍没等到 turn_state 就收工，
                // 避免任何一条路径漏发状态事件时把界面挂死。
                // 但要带轮次代数：接力到下一轮后，上一轮的兜底不能把下一轮停掉。
                if ("finished".equals(frame.type())) {
                    long epoch = streamEpoch.get();
                    Thread.ofVirtual().start(() -> {
                        try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                        if (streamEpoch.get() == epoch) streaming.set(false);
                    });
                }
                // 正文走 Markdown 渲染器（按行输出）；其它事件仍由 TuiRenderer 处理
                if ("model_delta".equals(frame.type())) {
                    Object raw = frame.data() == null ? null : frame.data().get("text");
                    for (var l : markdown.feed(raw == null ? "" : String.valueOf(raw))) {
                        printRendered(t, l, atLineStart);
                    }
                    t.writer().flush();
                    return;
                }
                // 一轮结束/挂起：把半行和还没输出的表格块吐完（否则它们永远不显示）
                if ("finished".equals(frame.type()) || "turn_state".equals(frame.type())) {
                    for (var l : markdown.flush()) printRendered(t, l, atLineStart);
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
            if (streaming.get()) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                t.writer().println("✗ 事件流中断：" + why
                    + "（服务端还在跑的话，结果仍会写进会话历史）");
                t.writer().flush();
            }
        } finally {
            streaming.set(false);
            // 恢复规范模式：下一步 readLine() 需要它（否则回显/行编辑全乱）
            try { t.setAttributes(prevAttrs); } catch (Exception ignored) { }
        }

        // ── 人在环：HITL pending → 按 callId 决策，服务端 resume 原 tool call，不重发原消息 ──
        if (!awaiting.get().isEmpty()) {
            handleApprovals(message, sessionId, t, reader, depth, awaiting.get());
        }
        // 独立问题不属于审批，也不阻塞 turn；流结束后单独捞 pending 并允许回答。
        handlePendingQuestions(sessionId, t, reader);
    }

    /** 处理审批；旧服务端路径仍保留自动重发，但独立问题必须继续处理。 */
    private void handleApprovals(String message, String sessionId, Terminal t,
                                 LineReader reader, int depth, List<String> awaiting) {
        var pending = getPendingApproval(sessionId);
        if (pending == null) {
            // 旧服务端/没有 pending 事件时保留旧授权路径，至少能继续。
            if (depth >= 2) return;
            String tool = awaiting.get(0);
            t.writer().println("⏸ 需要你确认：模型要调用 " + tool + "（本次**未执行**）");
            t.writer().flush();
            boolean allow = askYesNo(reader, "允许执行 " + tool + "？(y/N) ");
            postApproval(t, sessionId, tool, allow);
            if (allow) ask(message, t, reader, depth + 1);
            return;
        }
        int total = pending.calls().size();
        for (int i = 0; i < total; i++) {
            var call = pending.calls().get(i);
            boolean finalCall = i == total - 1;
            t.writer().println("⏸ 需要你确认：" + call.tool() + "（本次**未执行**）");
            t.writer().flush();
            boolean allow = askYesNo(reader, "允许执行 " + call.tool() + "？(y/N) ");
            DecisionStream streamed = finalCall
                ? decideWithStream(t, sessionId, pending.approvalId(), call.callId(), allow)
                : new DecisionStream(postDecision(t, sessionId, pending.approvalId(),
                    call.callId(), allow), null);
            var response = streamed.response();
            if (response == null) return;
            if (response.text() != null && !response.text().isBlank()
                    && (streamed.view() == null || !streamed.view().sawText())) {
                t.writer().println();
                t.writer().println(response.text());
                t.writer().flush();
            }
            if (response.resumed()) {
                t.writer().println(allow ? "✓ 已允许并继续" : "✓ 已拒绝并继续");
                t.writer().flush();
                // resume 可能又撞上新的 ASK；继续处理下一批，不能把界面留在“已继续”但实际挂起。
                if (response.awaitingUser() && depth < 2) {
                    var next = getPendingApproval(sessionId);
                    if (next != null && !next.calls().isEmpty()) {
                        handleApprovals(message, sessionId, t, reader, depth + 1, List.of());
                    } else {
                        t.writer().println("⏸ 仍有待审批项，请刷新后再决策");
                        t.writer().flush();
                    }
                }
                return;
            }
        }
        t.writer().println("✓ 决策已记录；若还有未决工具，请继续处理");
        t.writer().flush();
    }

    private void handlePendingQuestions(String sessionId, Terminal t, LineReader reader) {
        var questions = pendingQuestions(sessionId);
        if (questions.isEmpty()) return;
        for (var q : questions) {
            t.writer().println("❓ " + q.text());
            for (int i = 0; i < q.options().size(); i++) {
                t.writer().println("  " + (i + 1) + ") " + q.options().get(i));
            }
            String prompt = q.options().isEmpty()
                ? "回答（Enter 跳过，/withdraw 撤回）："
                : "输入选项编号或自由回答（Enter 跳过，/withdraw 撤回）：";
            String input;
            try {
                input = reader.readLine(prompt);
            } catch (org.jline.reader.EndOfFileException
                     | org.jline.reader.UserInterruptException e) {
                return;
            }
            if (input == null) return;
            String answer = input.strip();
            if (answer.isEmpty()) continue;
            if ("/withdraw".equalsIgnoreCase(answer)) {
                if (withdrawQuestion(t, sessionId, q.questionId())) {
                    t.writer().println("✓ 问题已撤回");
                }
                t.writer().flush();
                continue;
            }
            if (!q.options().isEmpty()) {
                try {
                    int index = Integer.parseInt(answer);
                    if (index >= 1 && index <= q.options().size()) {
                        answer = q.options().get(index - 1);
                    }
                } catch (NumberFormatException ignored) {
                    // 自由回答
                }
            }
            if (answerQuestion(t, sessionId, q.questionId(), answer)) {
                t.writer().println("✓ 回答已记录；发送下一条消息继续。");
            }
            t.writer().flush();
        }
    }

    record PendingQuestion(String questionId, String text, List<String> options) { }

    List<PendingQuestion> pendingQuestions(String sessionId) {
        try {
            var body = get("/api/sessions/" + encode(sessionId) + "/questions?status=pending");
            if (body == null) return List.of();
            var root = JsonUtils.parseObject(body);
            var arr = root == null ? null : root.getArray("questions");
            if (arr == null) return List.of();
            var out = new java.util.ArrayList<PendingQuestion>();
            for (int i = 0; i < arr.size(); i++) {
                var q = arr.getObject(i);
                if (q == null) continue;
                String id = q.getString("questionId");
                if (id == null || id.isBlank()) continue;
                var options = new java.util.ArrayList<String>();
                var oa = q.getArray("options");
                if (oa != null) {
                    for (int j = 0; j < oa.size(); j++) {
                        String option = oa.getString(j);
                        if (option != null && !option.isBlank()) options.add(option);
                    }
                }
                String text = q.getString("text");
                out.add(new PendingQuestion(id, text == null ? "" : text, List.copyOf(options)));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    boolean answerQuestion(Terminal t, String sessionId, String questionId, String answer) {
        try {
            var body = "{\"answer\":\"" + esc(answer) + "\",\"continue\":false}";
            var req = request("/api/sessions/" + encode(sessionId)
                    + "/questions/" + encode(questionId) + "/answer")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) return true;
            t(t, "✗ 回答失败：HTTP " + resp.statusCode() + " " + oneLine(resp.body()));
            return false;
        } catch (Exception e) {
            t(t, "✗ 回答失败：" + e.getMessage());
            return false;
        }
    }

    boolean withdrawQuestion(Terminal t, String sessionId, String questionId) {
        try {
            var req = request("/api/sessions/" + encode(sessionId)
                    + "/questions/" + encode(questionId) + "/withdraw")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) return true;
            t(t, "✗ 撤回失败：HTTP " + resp.statusCode() + " " + oneLine(resp.body()));
            return false;
        } catch (Exception e) {
            t(t, "✗ 撤回失败：" + e.getMessage());
            return false;
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String v = s.replaceAll("\\s+", " ").strip();
        return v.length() <= 120 ? v : v.substring(0, 120) + "…";
    }

    private static boolean isAwaitingUser(SessionEventClient.Frame frame) {
        return frame != null && frame.data() != null && "turn_state".equals(frame.type())
            && "AWAITING_USER".equals(String.valueOf(frame.data().get("state")));
    }

    private static void captureAwaiting(SessionEventClient.Frame frame,
                                        java.util.concurrent.atomic.AtomicReference<List<String>> out) {
        if (frame == null || frame.data() == null) return;
        Object raw = frame.data().get("awaitingTools");
        if (raw instanceof java.util.List<?> l && !l.isEmpty()) {
            out.set(l.stream().map(String::valueOf).toList());
        }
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
     * <p>事件流从 seq 0 回放，客户端不能用“时间戳大于提交时刻”判断新一轮：
     * 迟到的旧轮终态可能恰好落在后面。这里等到本次提交的 user 消息出现，
     * 从它的 data 里拿到 turnId；之后只放行同 turnId 的事件。
     * 老数据/轮次外事件没有 turnId 时保持兼容，不丢。
     */
    static final class TurnGate {
        private final String message;
        private final long queuedAt;
        private boolean active;
        private String turnId = "";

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
                return true;
            }
            return sameTurn(frame);
        }

        /** 事件是否正是这条排队消息的 user 记录（不改变开闸状态）。 */
        boolean matches(SessionEventClient.Frame frame) {
            return isOwnUserMessage(frame);
        }

        /** 已经在流里见过这条 user 记录时，轮到该 gate 就直接进入渲染。 */
        void markActive(SessionEventClient.Frame frame) {
            active = true;
            turnId = turnIdOf(frame);
        }

        private boolean sameTurn(SessionEventClient.Frame frame) {
            if (turnId.isBlank() || frame == null || frame.data() == null) return true;
            String other = turnIdOf(frame);
            // 没有 turnId 的是旧数据/轮次外事件，不能因为缺失就丢掉。
            return other.isBlank() || turnId.equals(other);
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

    private boolean askYesNo(LineReader reader, String prompt) {
        try {
            String ans = reader.readLine(prompt);
            return ans != null && (ans.equalsIgnoreCase("y") || ans.equalsIgnoreCase("yes")
                || ans.strip().equals("是") || ans.strip().equals("允许"));
        } catch (org.jline.reader.EndOfFileException
                 | org.jline.reader.UserInterruptException e) {
            return false;
        }
    }

    private record PendingApproval(String approvalId, List<Call> calls) {
        record Call(String callId, String tool) { }
    }

    private record DecisionResult(boolean resumed, String text, boolean awaitingUser) { }

    private PendingApproval getPendingApproval(String sessionId) {
        try {
            var req = request("/api/sessions/" + encode(sessionId) + "/approvals/pending")
                .timeout(Duration.ofSeconds(5)).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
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

    private DecisionResult postDecision(Terminal t, String sessionId, String approvalId,
                                        String callId, boolean granted) {
        try {
            var body = "{\"callId\":\"" + esc(callId) + "\",\"granted\":" + granted
                + ",\"hitl\":true}";
            var req = request("/api/sessions/" + encode(sessionId)
                    + "/approvals/" + encode(approvalId) + "/decide")
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                t(t, "✗ 审批失败：HTTP " + resp.statusCode());
                return null;
            }
            var root = JsonUtils.parseObject(resp.body());
            if (root == null) return new DecisionResult(false, null, false);
            return new DecisionResult(Boolean.TRUE.equals(root.getBoolean("resumed")),
                root.getString("text"),
                Boolean.TRUE.equals(root.getBoolean("awaitingUser")));
        } catch (Exception e) {
            t(t, "✗ 审批失败：" + e.getMessage());
            return null;
        }
    }

    private static void t(Terminal t, String text) {
        t.writer().println(text);
        t.writer().flush();
    }

    /** 记一条会话级授权（服务端只在下一次带 hitl=true 的请求里读它）。 */
    private void postApproval(Terminal t, String sessionId, String tool, boolean granted) {
        try {
            var body = "{\"tool\":\"" + esc(tool) + "\",\"granted\":" + granted + "}";
            var req = request("/api/sessions/" + encode(sessionId) + "/approvals")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("⚠ 授权记录失败：HTTP " + resp.statusCode());
                t.writer().flush();
            }
        } catch (Exception e) {
            t.writer().println("⚠ 授权记录失败：" + e.getMessage());
            t.writer().flush();
        }
    }

    // ── 状态与数据 ──────────────────────────────────────────

    /** 状态栏：**只在 IDLE 打一行**（不占固定行）。 */
    private void printStatus(Terminal t) {
        String online = healthy() ? "● 在线" : "○ 离线";
        // 「LLM ✓」只能表示"服务端有 key 且能出请求"；`/api/metrics/llm` 不报总调用数，
        // 所以这里如实显示：能连上就是 ?（未知），首轮跑过一次才知道。
        // 宁可显示"未知"，也不要把"没调用过"画成"可用"（与数据侧同一纪律）。
        String llm = "LLM ?";
        try {
            var resp = get("/api/metrics/llm");
            if (resp != null && resp.contains("\"requests\"")) {
                var m = java.util.regex.Pattern.compile("\"requests\":(\\d+)").matcher(resp);
                llm = m.find() && Long.parseLong(m.group(1)) > 0 ? "LLM ✓" : "LLM ?（还没调过）";
            }
        } catch (Exception ignored) { }
        String title = String.format("%s · %s · %s · 会话 %s    ⏎ 发送  / 命令  Ctrl+C 中断",
            online, account, llm, currentSession == null ? "main" : currentSession);
        t.writer().println("\u001b[2m" + title + "\u001b[0m");
        t.writer().flush();
    }

    /**
     * 数据抽屉（M1 版）：**用真实存在的端点**，缺的就明说缺。
     *
     * <p>`/api/data/coverage` 后端没有（404）—— 之前设计里写了它，属于"设计时假设"。
     * 现在改为：`/api/metrics/channels`（渠道限流与 429）+ 明确提示"覆盖度请看 Web 或 sqlite3"，
     * 而不是给一个假装有数据的空面板。
     */
    private void printDataCoverage(Terminal t) {
        for (String line : TuiPanels.channels(get("/api/metrics/channels"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** 启动时只提示存在待处理项，不阻塞输入；详情用 /approvals、/questions。 */
    private void printPendingOnStart(Terminal t) {
        String sid = currentSession;
        if (sid == null || sid.isBlank()) return;
        var pending = getPendingApproval(sid);
        if (pending != null && !pending.calls().isEmpty()) {
            t.writer().println("⏸ 有 " + pending.calls().size()
                + " 个待审批工具 —— /approvals 查看");
        }
        var questions = pendingQuestions(sid);
        if (!questions.isEmpty()) {
            t.writer().println("❓ 有 " + questions.size()
                + " 个待答问题 —— /questions 查看");
        }
        var q = queueSnapshot(sid);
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

    void approvalsCommand(Terminal t, String args) {
        String sid = currentSession;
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
            decideAllApprovals(t, currentSession, true);
        } else {
            decideApproval(t, currentSession, arg, true);
        }
    }

    void denyCommand(Terminal t, String args) {
        String arg = args == null ? "" : args.strip();
        if (arg.isBlank() || "all".equalsIgnoreCase(arg)) {
            decideAllApprovals(t, currentSession, false);
        } else {
            decideApproval(t, currentSession, arg, false);
        }
    }

    private record ResumeView(boolean sawText, List<String> awaiting) { }
    private record DecisionStream(DecisionResult response, ResumeView view) { }

    /**
     * 最后一个决策会触发服务端 resume；在发请求前先起一个事件流跟随线程。
     * HTTP decide 是同步的（服务端要等恢复轮跑完才返回），所以不能等响应再订阅。
     */
    private DecisionStream decideWithStream(Terminal t, String sessionId, String approvalId,
                                            String callId, boolean granted) {
        long after = 0;
        var status = queueSnapshot(sessionId);
        if (status == null) {
            // 旧服务端/状态接口异常：至少保留同步决策，不能因此拒绝审批。
            return new DecisionStream(postDecision(t, sessionId, approvalId, callId, granted), null);
        }
        after = status.lastSeq();
        final long afterSeq = after;
        long startedAt = System.currentTimeMillis();
        var stop = new AtomicBoolean(false);
        var view = new java.util.concurrent.atomic.AtomicReference<ResumeView>();
        Thread follower = Thread.ofVirtual().start(
            () -> view.set(streamResume(sessionId, afterSeq, startedAt, t, stop)));
        t.writer().println("⏳ 已提交恢复，订阅过程流…");
        t.writer().flush();
        DecisionResult response;
        try {
            response = postDecision(t, sessionId, approvalId, callId, granted);
        } catch (RuntimeException e) {
            stop.set(true);
            throw e;
        }
        if (response == null) stop.set(true);
        try {
            // 正常恢复轮会以 turn_state IDLE 自行结束；先给它一点时间把最后的
            // 正文/账单事件读完，再强制收口。
            follower.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (follower.isAlive()) {
            stop.set(true);
            follower.interrupt();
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
                                    Terminal t, AtomicBoolean stop) {
        final var awaiting = new java.util.concurrent.atomic.AtomicReference<List<String>>(List.of());
        final var sawText = new AtomicBoolean(false);
        final var deltaTurn = new java.util.concurrent.atomic.AtomicReference<String>("");
        final var atLineStart = new AtomicBoolean(true);
        var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
        var markdown = new MarkdownRenderer(mdWidth, ansiColors(t));
        try {
            var options = new SessionEventClient.Options(
                after, 2, 500, seq -> { }, () -> stop.get());
            events.stream(account, sessionId, options, frame -> {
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
                    captureAwaiting(frame, awaiting);
                    if ("IDLE".equals(st) || "AWAITING_USER".equals(st)) stop.set(true);
                }
                if ("finished".equals(frame.type()) || "turn_state".equals(frame.type())) {
                    for (var l : markdown.flush()) printRendered(t, l, atLineStart);
                    t.writer().flush();
                }
                if ("model_delta".equals(frame.type())) {
                    String text = frame.data() == null ? "" : String.valueOf(
                        frame.data().getOrDefault("text", ""));
                    if (!text.isBlank()) {
                        deltaTurn.set(String.valueOf(frame.data().getOrDefault("turnId", "")));
                        sawText.set(true);
                        for (var l : markdown.feed(text)) printRendered(t, l, atLineStart);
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
            if (!stop.get()) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                t.writer().println("✗ HITL 过程流中断：" + why);
                t.writer().flush();
            }
        } finally {
            stop.set(true);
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

    void questionsCommand(Terminal t, String args) {
        String sid = currentSession;
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        String[] a = args.isBlank() ? new String[0] : args.strip().split("\\s+", 3);
        if (a.length == 0) {
            printQuestions(t, sid);
            return;
        }
        String action = a[0].toLowerCase(java.util.Locale.ROOT);
        if ("answer".equals(action)) {
            if (a.length < 3 || a[1].isBlank()) {
                t.writer().println("用法：/questions answer <questionId> <回答>");
                t.writer().flush();
                return;
            }
            String questionId = a[1];
            String raw = a[2];
            var question = pendingQuestions(sid).stream()
                .filter(q -> questionId.equals(q.questionId())).findFirst().orElse(null);
            if (question == null) {
                t.writer().println("✗ 问题不在待答列表：" + questionId);
                t.writer().flush();
                return;
            }
            String answer = mapQuestionAnswer(raw, question.options());
            if (answerQuestion(t, sid, questionId, answer)) {
                t.writer().println("✓ 回答已记录；需要继续请发送下一条消息");
            }
            t.writer().flush();
            return;
        }
        if ("withdraw".equals(action)) {
            if (a.length < 2 || a[1].isBlank()) {
                t.writer().println("用法：/questions withdraw <questionId>");
                t.writer().flush();
                return;
            }
            if (withdrawQuestion(t, sid, a[1])) {
                t.writer().println("✓ 问题已撤回");
            }
            t.writer().flush();
            return;
        }
        // 兼容 /questions <sessionId> 查看其他会话。
        printQuestions(t, a[0]);
    }

    private static String mapQuestionAnswer(String raw, List<String> options) {
        if (options == null || options.isEmpty()) return raw;
        try {
            int index = Integer.parseInt(raw.strip());
            if (index >= 1 && index <= options.size()) return options.get(index - 1);
        } catch (NumberFormatException ignored) {
            // 自由回答
        }
        return raw;
    }

    private void printApprovals(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /approvals <id>）");
            t.writer().flush();
            return;
        }
        var body = get("/api/sessions/" + encode(sessionId) + "/approvals/pending");
        for (String line : TuiPanels.approvals(body, sessionId)) {
            t.writer().println(line);
        }
        if (body != null && body.contains("\"pending\":true")) {
            t.writer().println("  → /approvals approve|deny <callId> 直接决策");
        }
        t.writer().flush();
    }

    private void printQuestions(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /questions <id>）");
            t.writer().flush();
            return;
        }
        var body = get("/api/sessions/" + encode(sessionId) + "/questions?status=pending");
        for (String line : TuiPanels.questions(body, sessionId)) {
            t.writer().println(line);
        }
        if (body != null && !body.contains("\"questions\":[]")) {
            t.writer().println("  → /questions answer <questionId> <回答> | withdraw <questionId>");
        }
        t.writer().flush();
    }

    private void printSessions(Terminal t) {
        String body = get("/api/sessions");
        var ids = TuiCompleter.sessionIds(body);
        if (ids != null) {
            completer.updateSessions(ids);
            completer.addSession(currentSession);
        }
        for (String line : TuiPanels.sessions(body, currentSession)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    private void useSession(Terminal t, String sessionId) {
        if (sessionId.isBlank()) {
            t.writer().println("用法：/use <sessionId>（先用 /sessions 查看）");
            t.writer().flush();
            return;
        }
        if (!validSessionId(sessionId)) {
            t.writer().println("✗ 非法会话 id：" + sessionId);
            t.writer().flush();
            return;
        }
        String status = get("/api/sessions/" + encode(sessionId) + "/status");
        if (status == null) {
            t.writer().println("✗ 会话不存在：" + sessionId + "（新建请用 /new，再发一条消息）");
            t.writer().flush();
            return;
        }
        currentSession = sessionId;
        completer.addSession(sessionId);
        queuedTurns.clear();   // 旧会话的排队接力不能带到新会话
        t.writer().println("✓ 已切换到会话 " + sessionId);
        for (String line : TuiPanels.sessionStatus(status)) t.writer().println(line);
        t.writer().flush();
    }

    private void newSession(Terminal t, String requestedId) {
        String sessionId = requestedId.isBlank() ? newSessionId() : requestedId.strip();
        if (!validSessionId(sessionId)) {
            t.writer().println("✗ 非法会话 id：" + sessionId
                + "（只允许字母、数字、点、下划线、短横线，最长 64）");
            t.writer().flush();
            return;
        }
        currentSession = sessionId;
        completer.addSession(sessionId);
        queuedTurns.clear();
        t.writer().println("✓ 新会话 " + sessionId + "（发送下一条消息后落盘）");
        t.writer().flush();
    }

    private void printHistory(Terminal t, String sessionId) {
        String sid = sessionId == null || sessionId.isBlank() ? currentSession : sessionId;
        for (String line : TuiPanels.history(get("/api/chat/history"), sid)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /**
     * `/continue`：解除队列暂停，并在确有排队/运行任务时重新订阅事件流。
     *
     * <p>重启恢复的队列、以及其他客户端排入的队列，TUI 手里没有对应的
     * {@link TurnGate}；不能沿用 ask() 的“等本次 user 消息”逻辑。这里用
     * `/status.lastSeq` 作为游标，从继续之前的位置之后订阅，既不重放旧历史，
     * 也不会漏掉随后才写出的 queued user 消息。
     */
    void continueAndFollow(Terminal t, LineReader reader) {
        continueAndFollow(t, currentSession, reader);
    }

    void continueAndFollow(Terminal t, String sessionId, LineReader reader) {
        String sid = sessionId;
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        long startedAt = System.currentTimeMillis();
        QueueSnapshot before = queueSnapshot(sid);
        int queued = continueQueue(t, sid);
        if (queued < 0) return;
        currentSession = sid;
        t.writer().println("▶ 已继续发送（队列恢复）");
        t.writer().flush();

        boolean running = before != null && (before.running() || before.inflight() > 0);
        boolean hadQueued = (before != null && before.queued() > 0) || queued > 0;
        if (!running && !hadQueued) return;

        long after = before == null ? 0 : before.lastSeq();
        if (before == null) {
            // 旧服务端没有 lastSeq：从 0 订阅，但过滤掉继续之前的事件。
            after = 0;
        }
        followQueue(sid, after, startedAt, t, reader);
    }

    /**
     * 跟随队列的事件流，直到队列跑空。与 ask() 的区别：
     * 不按某条本地提交消息开闸，队列里的 user 消息由事件流自己给出。
     */
    private void followQueue(String sessionId, long after, long startedAt,
                             Terminal t, LineReader reader) {
        if (streaming.get()) return;
        streaming.set(true);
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
                        interruptServer(t);
                        t.writer().println("\n⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                        t.writer().flush();
                        return;
                    }
                }
            } catch (Exception ignored) { }
        });

        var mdWidth = Math.max(40, t.getWidth() > 0 ? t.getWidth() - 2 : 78);
        var markdown = new MarkdownRenderer(mdWidth, ansiColors(t));
        try {
            var options = new SessionEventClient.Options(
                after, 2, 500, seq -> { }, () -> !following.get());
            events.stream(account, sessionId, options, frame -> {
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
                    captureAwaiting(frame, awaiting);
                    if ("AWAITING_USER".equals(st)) {
                        following.set(false);
                    } else if ("IDLE".equals(st)) {
                        var q = queueSnapshot(sessionId);
                        if (q == null || !q.hasWork()) following.set(false);
                    }
                }
                if ("finished".equals(frame.type())) {
                    // turn_state 应由 TurnRunner 随后写出；漏发时用状态接口兜底。
                    Thread.ofVirtual().start(() -> {
                        try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                        if (!following.get()) return;
                        var q = queueSnapshot(sessionId);
                        if (q == null || !q.hasWork()) following.set(false);
                    });
                }
                if ("finished".equals(frame.type()) || "turn_state".equals(frame.type())) {
                    for (var l : markdown.flush()) printRendered(t, l, atLineStart);
                    t.writer().flush();
                }
                if ("model_delta".equals(frame.type())) {
                    String text = frame.data() == null ? "" : String.valueOf(
                        frame.data().getOrDefault("text", ""));
                    if (!text.isBlank()) {
                        deltaTurn.set(String.valueOf(frame.data().getOrDefault("turnId", "")));
                        for (var l : markdown.feed(text)) printRendered(t, l, atLineStart);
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
            streaming.set(false);
            try { t.setAttributes(prevAttrs); } catch (Exception ignored) { }
        }

        if (!awaiting.get().isEmpty()) {
            String msg = lastUser.get() == null || lastUser.get().isBlank()
                ? "（恢复排队任务）" : lastUser.get();
            handleApprovals(msg, sessionId, t, reader, 0, awaiting.get());
        }
        handlePendingQuestions(sessionId, t, reader);
    }

    private record QueueSnapshot(int queued, int inflight, boolean running,
                                 boolean paused, long lastSeq) {
        /** paused 时排队的不会自己动；但正在收尾的轮次仍值得等。 */
        boolean hasWork() {
            return inflight > 0 || running || (!paused && queued > 0);
        }
    }

    private QueueSnapshot queueSnapshot(String sessionId) {
        try {
            var json = get("/api/sessions/" + encode(sessionId) + "/status");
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

    private static long num(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            Long v = o.getLong(k);
            return v == null ? 0 : v;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private void printSessionStatus(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /status <id>）");
            t.writer().flush();
            return;
        }
        for (String line : TuiPanels.sessionStatus(
            get("/api/sessions/" + encode(sessionId) + "/status"))) {
            t.writer().println(line);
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
        for (String line : TuiPanels.run(get("/api/runs/" + encode(arg)))) {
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
            var req = request("/api/runs/" + encode(runId) + "/cancel")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() == 200 || resp.statusCode() == 409) {
                for (String line : TuiPanels.runCancel(body)) t.writer().println(line);
            } else {
                t.writer().println("✗ 取消请求失败：HTTP " + resp.statusCode()
                    + " " + oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 取消请求失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void printWatch(Terminal t) {
        for (String line : TuiPanels.watch(get("/api/watch"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void rewind(Terminal t, String args, LineReader reader) {
        rewind(t, args, prompt -> askYesNo(reader, prompt));
    }

    /**
     * 回退前确认。抽成 Predicate 是为了测试能在不伪造 JLine 终端的情况下覆盖
     * “确认前不发请求”这条最关键的安全语义。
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
        String sid = currentSession;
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
            var body = "{\"throughTurnId\":\"" + esc(turnId)
                + "\",\"reason\":\"" + esc(reason) + "\"}";
            var req = request("/api/sessions/" + encode(sid) + "/rewind")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            var out = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 回退失败：HTTP " + resp.statusCode() + " " + oneLine(out));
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

    private void resumeSchedule(Terminal t, String scheduleId) {
        if (scheduleId.isBlank()) {
            t.writer().println("用法：/sched resume <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        try {
            var req = request("/api/schedules/" + encode(scheduleId) + "/resume")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            boolean resumed = resp.statusCode() / 100 == 2
                && resp.body() != null && resp.body().contains("\"resumed\":true");
            if (resumed) {
                t.writer().println("✓ 已恢复定时任务 " + scheduleId);
            } else if (resp.statusCode() == 404) {
                t.writer().println("✗ 未找到定时任务 " + scheduleId);
            } else {
                t.writer().println("✗ 恢复失败：HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            t.writer().println("✗ 恢复失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void pauseSchedule(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched pause <scheduleId>");
            t.writer().flush();
            return;
        }
        try {
            var req = request("/api/schedules/" + encode(scheduleId) + "/pause")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2
                    && resp.body() != null && resp.body().contains("\"paused\":true")) {
                t.writer().println("⏸ 已暂停定时任务 " + scheduleId);
            } else if (resp.statusCode() == 404) {
                t.writer().println("✗ 未找到定时任务 " + scheduleId);
            } else {
                t.writer().println("✗ 暂停失败：HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            t.writer().println("✗ 暂停失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void runSchedule(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched run <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        try {
            var req = request("/api/schedules/" + encode(scheduleId) + "/run")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 == 2) {
                t.writer().println("▶ 已提交手动运行 " + scheduleId
                    + "；结果会写入 /sched runs " + scheduleId);
            } else if (resp.statusCode() == 409) {
                t.writer().println("! 任务已在手动运行，未重复提交");
            } else {
                t.writer().println("✗ 运行失败：HTTP " + resp.statusCode() + " " + oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 运行失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    private void printSchedules(Terminal t) {
        String body = get("/api/schedules");
        var ids = TuiCompleter.scheduleIds(body);
        if (ids != null) completer.updateSchedules(ids);
        for (String line : TuiPanels.schedules(body)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /**
     * 刷新动态补全缓存：只缓存，不参与补全调用链。
     * 解析失败/接口不可用时保留旧缓存，不能因为一次 500 把可用 id 清空。
     */
    void refreshCompletionIds() {
        var sessions = TuiCompleter.sessionIds(get("/api/sessions"));
        if (sessions != null) {
            completer.updateSessions(sessions);
            completer.addSession(currentSession);
        }
        var schedules = TuiCompleter.scheduleIds(get("/api/schedules"));
        if (schedules != null) completer.updateSchedules(schedules);
    }

    void printScheduleRuns(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched runs <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        for (String line : TuiPanels.scheduleRuns(
                get("/api/schedules/" + encode(scheduleId) + "/runs"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    // ── 诊断 / 回测 / 用量（M3）────────────────────────────

    /**
     * `/diag`：订阅诊断 SSE，边跑边打节点行，结尾给汇总。
     *
     * <p>节点 `start` 不占屏（只记时间），`done` 打一行带耗时 —— 40 节点平铺会淹掉结论。
     */
    void diagnose(String args, Terminal t) {
        // 默认 light：21 节点跳过辩论（full 要 30 节点、5~10 分钟、多次 LLM）。
        // 想看完整辩论必须显式要 —— 默认值应该是"便宜的那个"。
        String[] a = args.isBlank() ? new String[0] : args.split("\\s+");
        String code = a.length > 0 ? a[0] : "";
        String mode = a.length > 1 ? a[1].strip().toLowerCase(java.util.Locale.ROOT) : "light";
        if (!"light".equals(mode) && !"full".equals(mode) && !"agent".equals(mode)) {
            mode = "light";
        }
        if (code.isBlank()) {
            t.writer().println("用法：/diag 600519 [light|full|agent]（默认 light）");
            t.writer().flush();
            return;
        }
        var diag = new TuiDiagnosis();
        boolean tty = Tty.isInteractive();
        t.writer().println("⏺ 诊断 " + code + "（" + mode + "）…");
        t.writer().flush();
        try {
            sse("/api/analysis/" + code + "/stream?mode=" + mode, data -> {
                try {
                    var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(data);
                    String node = o.getString("node");
                    String status = o.getString("status");
                    if (node != null && "result".equals(status)) {
                        // 结论文在 **extra** 里（实测：顶层没有 decision）
                        var extra = o.getObject("extra");
                        if (extra != null) {
                            String d = extra.getString("decision");
                            Integer c = extra.getInt("confidence");
                            Integer cal = extra.getInt("calibratedConfidence");
                            Boolean applied = extra.getBoolean("calibrationApplied");
                            Integer samples = extra.getInt("calibrationSamples");
                            Double pos = extra.getDouble("position");
                            diag.onResult(d, c == null ? -1 : c,
                                cal == null && c != null ? c : (cal == null ? -1 : cal),
                                Boolean.TRUE.equals(applied),
                                samples == null ? 0 : samples,
                                pos == null ? -1 : pos);
                        }
                        return;
                    }
                    if (node != null) {
                        Integer prog = o.getInt("progress");
                        for (String line : diag.onEvent(node, status, o.getString("label"),
                                prog == null ? 0 : prog, System.currentTimeMillis())) {
                            t.writer().println(line);
                        }
                        if (tty) {
                            String live = diag.liveLine();
                            if (live != null) {
                                t.writer().print("\r\u001b[2K" + live);
                            }
                        }
                        t.writer().flush();
                    }
                } catch (RuntimeException ignored) { }
            });
        } catch (Exception e) {
            t.writer().println("\n✗ 诊断中断：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        for (String line : diag.tree()) t.writer().println(line);
        t.writer().flush();
    }

    /** `/bt [策略] [起] [止]`：提交回测 → 轮询进度 → 打结果摘要。 */
    private void backtest(String args, Terminal t) {
        String[] a = args.isBlank() ? new String[0] : args.split("\\s+");
        if (a.length > 0 && "cancel".equalsIgnoreCase(a[0])) {
            cancelBacktest(t, a.length > 1 ? a[1] : "");
            return;
        }
        String strategy = a.length > 0 ? a[0] : "momentum";
        String start = a.length > 1 ? a[1] : "2024-01-01";
        String end = a.length > 2 ? a[2] : java.time.LocalDate.now().toString();
        try {
            var req = request("/api/backtest/run?strategy="
                    + strategy + "&start=" + start + "&end=" + end)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            String runId = firstMatch(resp.body(), "\"runId\"\\s*:\\s*\"([^\"]+)\"");
            if (runId == null) {
                t.writer().println("✗ 提交失败：HTTP " + resp.statusCode() + " " + resp.body());
                t.writer().flush();
                return;
            }
            t.writer().println("⏺ 回测 " + strategy + " " + start + "→" + end + "（runId=" + runId + "）");
            t.writer().flush();
            long deadline = System.currentTimeMillis() + 15 * 60 * 1000;
            String last = "";
            boolean sawRunning = false;
            boolean failed = false;
            int idleTicks = 0;
            while (System.currentTimeMillis() < deadline) {
                String json = get("/api/backtest/progress?runId=" + runId);
                String line = TuiPanels.backtestProgress(json);
                if (!line.equals(last)) {
                    t.writer().println(line);
                    t.writer().flush();
                    last = line;
                }
                boolean running = json != null && json.contains("\"running\":true");
                if (line.contains("回测失败")) {
                    failed = true;
                    break;                  // 失败就立刻收口，不必再等 10 秒
                }
                if (running) {
                    sawRunning = true;
                    idleTicks = 0;
                } else {
                    idleTicks++;
                    // 竞态：刚提交时引擎还没把 running 置 true。
                    // 判据 =「见过 running 之后又停了」或「连续 5 次（约 10s）都没起来」
                    if (sawRunning || idleTicks >= 5) break;
                }
                Thread.sleep(2000);
            }
            if (!sawRunning) {
                t.writer().println("（回测未启动或极快完成 —— 直接看结果）");
                t.writer().flush();
            }
            if (failed) {
                t.writer().flush();
                return;                      // 失败原因已经打印过
            }
            // 结果落盘可能比进度结束晚一点：给几秒重试，别立刻说"取不到"
            String result = null;
            for (int i = 0; i < 10 && result == null; i++) {
                result = get("/api/backtest/results/" + runId);
                if (result == null) Thread.sleep(1000);
            }
            t.writer().println(result == null
                ? "（结果未持久化；若原因是缺预计算数据，先跑 POST /api/precompute/factor）"
                : summarizeBacktest(result));
        } catch (Exception e) {
            t.writer().println("✗ 回测失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        t.writer().flush();
    }

    void cancelBacktest(Terminal t, String runId) {
        if (runId == null || runId.isBlank()) {
            t.writer().println("用法：/bt cancel <runId>（runId 在 /bt 提交时显示）");
            t.writer().flush();
            return;
        }
        try {
            var req = request("/api/backtest/cancel?runId=" + encode(runId))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 == 2) {
                t.writer().println("⏹ 已提交取消 " + runId + "；回测会在下一个交易日边界停下");
            } else if (resp.statusCode() == 409) {
                t.writer().println("! 回测已结束，无法取消");
            } else {
                t.writer().println("✗ 取消失败：HTTP " + resp.statusCode() + " " + oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 取消失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    /** 回测结果摘要：只取几个能判断好坏的数（不打印整份 JSON）。 */
    private String summarizeBacktest(String json) {
        var sb = new StringBuilder("─ 回测结果：");
        for (String k : new String[]{"totalReturn", "annualReturn", "sharpe", "maxDrawdown", "winRate", "tradeCount"}) {
            String v = firstMatch(json, "\"" + k + "\"\\s*:\\s*([-0-9.eE]+)");
            if (v != null) sb.append(' ').append(k).append('=').append(v);
        }
        return sb.length() > 7 ? sb.toString() : "─ 回测完成（结果字段未识别）";
    }

    /** `/report`：准确率报告；与 Web `/reports` 共用同一份 API 与口径。 */
    private void printAccuracy(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/report [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        // 用 TUI 的 --account 选择本地账户；不带 header 会回到当前 local 账户。
        String stats = getForAccount("/api/ledger/stats?source=" + source);
        String pending = "diagnosis".equals(source)
            ? getForAccount("/api/ledger/pending") : null;
        for (String line : TuiPanels.accuracyReport(stats, pending)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/calibrate`：重新计算校准快照（只读，不改账本）。 */
    private void runCalibration(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/calibrate [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        String json = postJsonForAccount("/api/commands/refresh_calibration",
            "{\"source\":\"" + source + "\"}");
        for (String line : TuiPanels.commandResult(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/export`：生成与 Web 相同的报告并写到当前目录。 */
    private void exportAccuracyReport(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/export [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        String json = postJsonForAccount("/api/commands/export_accuracy_report",
            "{\"source\":\"" + source + "\"}");
        try {
            var r = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            if (!"OK".equals(r.getString("status"))) {
                for (String line : TuiPanels.commandResult(json)) t.writer().println(line);
                t.writer().flush();
                return;
            }
            var data = r.getObject("data");
            String content = data == null ? null : data.getString("content");
            String rawName = data == null ? null : data.getString("filename");
            if (content == null || content.isBlank()) {
                t.writer().println("✗ 报告正文为空，未写文件");
                t.writer().flush();
                return;
            }
            String name = rawName == null || rawName.isBlank()
                ? "accuracy-report.md" : Path.of(rawName).getFileName().toString();
            Path out = Path.of(name).toAbsolutePath();
            Files.writeString(out, content, java.nio.charset.StandardCharsets.UTF_8);
            t.writer().println("✓ 报告已导出：" + out + "（" + content.length() + " 字符）");
        } catch (Exception e) {
            t.writer().println("✗ 导出失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        t.writer().flush();
    }

    /** `/backfill`：显式确认后才发 confirm=true，避免误触回填。 */
    void runBackfill(Terminal t, LineReader reader) {
        runBackfill(t, prompt -> askYesNo(reader, prompt));
    }

    void runBackfill(Terminal t, java.util.function.Predicate<String> confirm) {
        t.writer().println("将回填所有已到期、尚未判责的决策；这会写入账本。");
        t.writer().flush();
        if (!confirm.test("确认回填？[y/N]：")) {
            t.writer().println("已取消，未回填");
            t.writer().flush();
            return;
        }
        String json = postJsonForAccount("/api/commands/ledger_backfill",
            "{\"confirm\":true}");
        for (String line : TuiPanels.commandResult(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/audit [WEB|TUI|AGENT] [status] [limit] [offset]`：命令审计，服务端过滤/翻页。 */
    void printAudit(Terminal t, String args) {
        String origin = null, status = null;
        int limit = 20, offset = 0;
        if (args != null && !args.isBlank()) {
            String[] a = args.strip().split("\\s+");
            if (a.length > 0) origin = a[0].toUpperCase(java.util.Locale.ROOT);
            if (a.length > 1) status = a[1].toUpperCase(java.util.Locale.ROOT);
            try {
                if (a.length > 2 && !a[2].isBlank()) limit = Integer.parseInt(a[2]);
                if (a.length > 3 && !a[3].isBlank()) offset = Integer.parseInt(a[3]);
            } catch (NumberFormatException e) {
                t.writer().println("用法：/audit [origin] [status] [limit] [offset]");
                t.writer().flush();
                return;
            }
            limit = Math.max(1, Math.min(200, limit));
            offset = Math.max(0, offset);
        }
        String path = "/api/commands/audit?limit=" + limit + "&offset=" + offset;
        if (origin != null && !origin.isBlank()) path += "&origin=" + encode(origin);
        if (status != null && !status.isBlank()) path += "&status=" + encode(status);
        String json = getForAccount(path);
        for (String line : TuiPanels.audit(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    private void printLlm(Terminal t) {
        for (String line : com.jujin.agent.cli.TuiPanels.llm(get("/api/metrics/llm"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** 逐行读 SSE（`data: {json}`），每帧回调一次。 */
    void sse(String url, java.util.function.Consumer<String> onData) throws Exception {
        var req = request(url)
            .timeout(Duration.ofMinutes(30)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() / 100 != 2) {
            String body;
            try (var in = resp.body()) {
                body = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            String why = body.isBlank() ? "" : " " + oneLine(body);
            throw new java.io.IOException("SSE 请求失败：HTTP " + resp.statusCode() + why);
        }
        try (var in = resp.body();
             var br = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("data:")) onData.accept(line.substring(5).strip());
            }
        }
    }

    private static String firstMatch(String s, String regex) {
        var m = java.util.regex.Pattern.compile(regex).matcher(s == null ? "" : s);
        return m.find() ? m.group(1) : null;
    }

    // ── HTTP 小工具 ─────────────────────────────────────────

    boolean healthy() {
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/healthz"))
                .timeout(Duration.ofSeconds(3)).GET().build();
            return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private String get(String path) {
        try {
            var b = request(path)
                .timeout(Duration.ofSeconds(5)).GET();
            var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() / 100 == 2 ? resp.body() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 报告类读取与普通读取走同一条账户头路径；保留语义化别名。 */
    private String getForAccount(String path) {
        return get(path);
    }

    /** 发送 JSON 命令并保留错误响应体，便于面板显示后端给出的原因。 */
    private String postJsonForAccount(String path, String body) {
        try {
            var b = request(path)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-JJ-Command-Origin", "tui")
                .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(body));
            var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            String out = resp.body();
            if (out != null && !out.isBlank()) return out;
            return "{\"status\":\"FAILED\",\"message\":\"HTTP " + resp.statusCode() + "\"}";
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return "{\"status\":\"FAILED\",\"message\":\"" + esc(why) + "\"}";
        }
    }

    /** 排队位置：服务端 202 里带 {@code "queuePosition":"queued(N)"}；未排队返回 null。 */
    static String queuedPosition(String json) {
        if (json == null || !json.contains("\"queued\":true")) return null;
        int i = json.indexOf("\"queuePosition\"");
        if (i < 0) return "?";
        int q1 = json.indexOf('"', json.indexOf(':', i) + 1);
        int q2 = q1 > 0 ? json.indexOf('"', q1 + 1) : -1;
        String raw = q1 > 0 && q2 > q1 ? json.substring(q1 + 1, q2) : "?";
        int l = raw.indexOf('(');
        int r = raw.indexOf(')', l + 1);
        return l >= 0 && r > l ? raw.substring(l + 1, r) : raw;
    }

    /**
     * 流式期间允许的少数命令。
     *
     * <p>只放"和当前这一轮/队列直接相关"的两个：其它命令往往要读服务端状态并打印面板，
     * 在流式输出中间插入会互相踩行，等这一轮结束再敲更清楚。
     *
     * @return true = 已处理（继续等按键）；false = 应结束读取（如 Ctrl+C 的等价路径）
     */
    /** 忙时输入的分类（抽成静态方法以便单测）。 */
    enum BusyInput { EMPTY, COMMAND, MESSAGE }

    static BusyInput busyInputKind(String text) {
        if (text == null || text.isBlank()) return BusyInput.EMPTY;
        return text.strip().startsWith("/") ? BusyInput.COMMAND : BusyInput.MESSAGE;
    }

    private boolean commandWhileBusy(Terminal t, String line) {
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
                continueQueue(t);
                t.writer().println("▶ 已继续发送（队列恢复）");
                t.writer().flush();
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
    private boolean isShiftEnter(Terminal t) throws Exception {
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
    private void steerServer(Terminal t, String message) {
        var sid = currentSession;
        if (sid == null) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        try {
            var body = "{\"message\":\"" + esc(message) + "\",\"hitl\":true}";
            var req = request("/api/sessions/" + encode(sid) + "/steer")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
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
    private void submitWhileBusy(Terminal t, String message) {
        // 先登记再做请求：服务端可能在这条请求返回前就把事件推过来。
        var gate = new TurnGate(message, System.currentTimeMillis());
        queuedTurns.add(gate);
        try {
            var body = chatBody(message, currentSession);
            var req = request("/api/chat/async")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            var pos = queuedPosition(resp.body());
            if (pos != null) {
                t.writer().println("📥 已排队（第 " + pos + " 位）—— 本轮结束后自动继续显示");
            } else if (resp.statusCode() == 429) {
                queuedTurns.remove(gate);
                t.writer().println("⚠ 排队已满，这条没发出去");
            } else if (resp.statusCode() / 100 != 2) {
                queuedTurns.remove(gate);
                t.writer().println("✗ 提交失败：HTTP " + resp.statusCode());
            } else {
                // 竞态下服务端可能已经把它当成新一轮开始；保留 gate 等事件。
                t.writer().println("✓ 已提交");
            }
        } catch (Exception e) {
            queuedTurns.remove(gate);
            t.writer().println("✗ 提交失败：" + e.getMessage());
        }
    }

    /** 通知服务端停止当前这一轮（会同时暂停队列）。 */
    private boolean interruptServer(Terminal t) {
        var sid = currentSession;
        if (sid == null) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return false;
        }
        return post(t, "/api/sessions/" + encode(sid) + "/interrupt");
    }

    /** 继续发送（解除暂停）。返回队列入队数；失败返回 -1。 */
    private int continueQueue(Terminal t) {
        return continueQueue(t, currentSession);
    }

    private int continueQueue(Terminal t, String sessionId) {
        var sid = sessionId;
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return -1;
        }
        try {
            var req = request("/api/sessions/" + encode(sid) + "/continue")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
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

    /** 所有 TUI 请求都带账户头；否则 --account 只对报告生效。 */
    private HttpRequest.Builder request(String path) {
        var b = HttpRequest.newBuilder(URI.create(base + path));
        if (account != null && !account.isBlank()) {
            b.header("X-JJ-Account", account);
        }
        return b;
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    private boolean post(Terminal t, String path) {
        try {
            var req = request(path)
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 请求失败：HTTP " + resp.statusCode() + " " + resp.body());
                t.writer().flush();
                return false;
            }
            return true;
        } catch (Exception e) {
            t.writer().println("✗ 请求失败：" + e.getMessage());
            t.writer().flush();
            return false;
        }
    }

    static String extractSessionId(String json) {
        int i = json == null ? -1 : json.indexOf("\"sessionId\"");
        if (i < 0) return null;
        int c = json.indexOf(':', i);
        int q1 = json.indexOf('"', c + 1);
        int q2 = q1 > 0 ? json.indexOf('"', q1 + 1) : -1;
        return q1 > 0 && q2 > q1 ? json.substring(q1 + 1, q2) : null;
    }

    private Path historyFile() {
        Path p = Path.of(System.getProperty("user.home"), ".jujin-agent", "tui_history");
        try {
            Files.createDirectories(p.getParent());
        } catch (IOException ignored) { }
        return p;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "");
    }
}
