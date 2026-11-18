package com.jujin.agent.cli;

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
    final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();
    /** SSE 客户端要用**同一个 base**：默认构造落在 8080，而 TUI 可能连 18099（踩过）。 */
    private final SessionEventClient events;
    private final TuiCompleter completer = new TuiCompleter();
    private final TuiSessionController sessions = new TuiSessionController(this);
    private final TuiReportCommands reports = new TuiReportCommands(this);
    private final TuiApprovalController approvals = new TuiApprovalController(this, sessions);
    private final TuiQuestionController questions = new TuiQuestionController(this);
    private final TuiBusyInput busy = new TuiBusyInput(this);
    private final TuiQueueFollow queueFollow = new TuiQueueFollow(this);
    private final TuiTurnStream turnStream = new TuiTurnStream(this);

    // 兼容测试直接调用；实现已移入 TuiApprovalController。
    void approvalsCommand(Terminal t, String args) {
        approvals.approvalsCommand(t, args);
    }

    void approveCommand(Terminal t, String args) {
        approvals.approveCommand(t, args);
    }

    void denyCommand(Terminal t, String args) {
        approvals.denyCommand(t, args);
    }
    private final TuiScheduleController schedules = new TuiScheduleController(this);
    private final AtomicBoolean streaming = new AtomicBoolean(false);
    /** 当前会话 id —— /stop、/continue 与 Ctrl+C 都要用它，而它们不在 ask() 的作用域里。 */
    private volatile String currentSession;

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

    String account() { return account; }

    SessionEventClient events() { return events; }

    /** 切换当前会话：补全缓存与排队接力都要跟着换，旧队列不能带过去。 */
    void switchSession(String sessionId) {
        currentSession = sessionId;
        completer.addSession(sessionId);
        clearQueuedTurns();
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
    static void printRendered(Terminal t, String text, AtomicBoolean atLineStart) {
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
    static boolean ansiColors(Terminal t) {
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
            case "/sessions" -> sessions.printSessions(t);
            case "/approvals" -> approvals.approvalsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/approve" -> approvals.approveCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/deny" -> approvals.denyCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/questions" -> questionsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/use" -> sessions.useSession(t, p.length > 1 ? p[1].strip() : "");
            case "/new" -> sessions.newSession(t, p.length > 1 ? p[1].strip() : "");
            case "/status" -> sessions.printSessionStatus(t, p.length > 1 ? p[1].strip() : currentSession);
            case "/history" -> sessions.printHistory(t, p.length > 1 ? p[1].strip() : currentSession);
            case "/run" -> runCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/run-cancel" -> cancelRun(t, p.length > 1 ? p[1].strip() : "");
            case "/watch" -> printWatch(t);
            case "/rewind" -> rewind(t, p.length > 1 ? p[1].strip() : "", reader);
            case "/sched" -> {
                String arg = p.length > 1 ? p[1].strip() : "";
                if (arg.equals("resume") || arg.startsWith("resume ")) {
                    schedules.resumeSchedule(t, arg.equals("resume") ? ""
                        : arg.substring("resume ".length()).strip());
                } else if (arg.equals("runs") || arg.startsWith("runs ")) {
                    schedules.printScheduleRuns(t, arg.equals("runs") ? ""
                        : arg.substring("runs ".length()).strip());
                } else if (arg.equals("pause") || arg.startsWith("pause ")) {
                    schedules.pauseSchedule(t, arg.equals("pause") ? ""
                        : arg.substring("pause ".length()).strip());
                } else if (arg.equals("run") || arg.startsWith("run ")) {
                    schedules.runSchedule(t, arg.equals("run") ? ""
                        : arg.substring("run ".length()).strip());
                } else {
                    schedules.printSchedules(t);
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


    // ── 流式执行 —— 实现见 TuiTurnStream；保留 ask 委托给命令分发与审批重发 ──

    private void ask(String message, Terminal t, LineReader reader) {
        turnStream.ask(message, t, reader);
    }

    private void ask(String message, Terminal t, LineReader reader, int depth) {
        turnStream.ask(message, t, reader, depth);
    }

    /** 处理审批；旧服务端路径仍保留自动重发，但独立问题必须继续处理。 */
    void handleApprovals(String message, String sessionId, Terminal t,
                                 LineReader reader, int depth, List<String> awaiting) {
        var pending = approvals.getPendingApproval(sessionId);
        if (pending == null) {
            // 旧服务端/没有 pending 事件时保留旧授权路径，至少能继续。
            if (depth >= 2) return;
            String tool = awaiting.get(0);
            t.writer().println("⏸ 需要你确认：模型要调用 " + tool + "（本次**未执行**）");
            t.writer().flush();
            boolean allow = askYesNo(reader, "允许执行 " + tool + "？(y/N) ");
            approvals.postApproval(t, sessionId, tool, allow);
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
            TuiApprovalController.DecisionStream streamed = finalCall
                ? approvals.decideWithStream(t, sessionId, pending.approvalId(), call.callId(), allow)
                : new TuiApprovalController.DecisionStream(approvals.postDecision(t, sessionId, pending.approvalId(),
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
                    var next = approvals.getPendingApproval(sessionId);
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


    static String oneLine(String s) {
        if (s == null) return "";
        String v = s.replaceAll("\\s+", " ").strip();
        return v.length() <= 120 ? v : v.substring(0, 120) + "…";
    }

    static boolean isAwaitingUser(SessionEventClient.Frame frame) {
        return frame != null && frame.data() != null && "turn_state".equals(frame.type())
            && "AWAITING_USER".equals(String.valueOf(frame.data().get("state")));
    }

    static void captureAwaiting(SessionEventClient.Frame frame,
                                        java.util.concurrent.atomic.AtomicReference<List<String>> out) {
        if (frame == null || frame.data() == null) return;
        Object raw = frame.data().get("awaitingTools");
        if (raw instanceof java.util.List<?> l && !l.isEmpty()) {
            out.set(l.stream().map(String::valueOf).toList());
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

    boolean askYesNo(LineReader reader, String prompt) {
        try {
            String ans = reader.readLine(prompt);
            return ans != null && (ans.equalsIgnoreCase("y") || ans.equalsIgnoreCase("yes")
                || ans.strip().equals("是") || ans.strip().equals("允许"));
        } catch (org.jline.reader.EndOfFileException
                 | org.jline.reader.UserInterruptException e) {
            return false;
        }
    }

    static void t(Terminal t, String text) {
        t.writer().println(text);
        t.writer().flush();
    }

    /** 记一条会话级授权（服务端只在下一次带 hitl=true 的请求里读它）。 */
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
        var pending = approvals.getPendingApproval(sid);
        if (pending != null && !pending.calls().isEmpty()) {
            t.writer().println("⏸ 有 " + pending.calls().size()
                + " 个待审批工具 —— /approvals 查看");
        }
        var questions = pendingQuestions(sid);
        if (!questions.isEmpty()) {
            t.writer().println("❓ 有 " + questions.size()
                + " 个待答问题 —— /questions 查看");
        }
        var q = sessions.queueSnapshot(sid);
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

    // ── 独立问题 —— 实现见 TuiQuestionController；保留同名委托给测试/命令分发 ──

    void questionsCommand(Terminal t, String args) {
        questions.questionsCommand(t, args);
    }

    void printQuestions(Terminal t, String sessionId) {
        questions.printQuestions(t, sessionId);
    }

    List<PendingQuestion> pendingQuestions(String sessionId) {
        return questions.pendingQuestions(sessionId);
    }

    boolean answerQuestion(Terminal t, String sessionId, String questionId, String answer) {
        return questions.answerQuestion(t, sessionId, questionId, answer);
    }

    boolean withdrawQuestion(Terminal t, String sessionId, String questionId) {
        return questions.withdrawQuestion(t, sessionId, questionId);
    }

    void handlePendingQuestions(String sessionId, Terminal t, LineReader reader) {
        questions.handlePendingQuestions(sessionId, t, reader);
    }

    /** 问题条目（跨类/测试引用的形状，故留在主类）。 */
    record PendingQuestion(String questionId, String text, List<String> options) { }


    /**
     * `/continue`：解除队列暂停，并在确有排队/运行任务时重新订阅事件流。
     *
     * <p>重启恢复的队列、以及其他客户端排入的队列，TUI 手里没有对应的
     * {@link TuiTurnStream.TurnGate}；不能沿用 ask() 的“等本次 user 消息”逻辑。这里用
     * `/status.lastSeq` 作为游标，从继续之前的位置之后订阅，既不重放旧历史，
     * 也不会漏掉随后才写出的 queued user 消息。
     */
    // ── 队列跟随 —— 实现见 TuiQueueFollow ──

    void continueAndFollow(Terminal t, LineReader reader) {
        queueFollow.continueAndFollow(t, reader);
    }

    void continueAndFollow(Terminal t, String sessionId, LineReader reader) {
        queueFollow.continueAndFollow(t, sessionId, reader);
    }

    /** 只换当前会话（不清队列）：/continue 恢复的正是旧队列。 */
    void setCurrentSession(String sessionId) {
        currentSession = sessionId;
        completer.addSession(sessionId);
    }

    boolean streaming() {
        return streaming.get();
    }

    void streaming(boolean value) {
        streaming.set(value);
    }

    TuiSessionController sessions() {
        return sessions;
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

    // 兼容测试直接调用；实现已移入 TuiScheduleController。
    void pauseSchedule(Terminal t, String scheduleId) {
        schedules.pauseSchedule(t, scheduleId);
    }

    void runSchedule(Terminal t, String scheduleId) {
        schedules.runSchedule(t, scheduleId);
    }

    void refreshCompletionIds() {
        schedules.refreshCompletionIds();
    }

    // ── 诊断 / 回测 / 用量（M3）—— 实现见 TuiReportCommands ──

    void diagnose(String args, Terminal t) {
        reports.diagnose(args, t);
    }

    void backtest(String args, Terminal t) {
        reports.backtest(args, t);
    }

    void cancelBacktest(Terminal t, String runId) {
        reports.cancelBacktest(t, runId);
    }

    void printAccuracy(Terminal t, String sourceArg) {
        reports.printAccuracy(t, sourceArg);
    }

    void runCalibration(Terminal t, String sourceArg) {
        reports.runCalibration(t, sourceArg);
    }

    void exportAccuracyReport(Terminal t, String sourceArg) {
        reports.exportAccuracyReport(t, sourceArg);
    }

    void runBackfill(Terminal t, LineReader reader) {
        reports.runBackfill(t, reader);
    }

    void runBackfill(Terminal t, java.util.function.Predicate<String> confirm) {
        reports.runBackfill(t, confirm);
    }

    void printAudit(Terminal t, String args) {
        reports.printAudit(t, args);
    }

    void printLlm(Terminal t) {
        reports.printLlm(t);
    }

    /** 逐行读 SSE（目前只有 /diag 用；实现见 TuiReportCommands）。 */
    void sse(String url, java.util.function.Consumer<String> onData) throws Exception {
        reports.sse(url, onData);
    }


    static String firstMatch(String s, String regex) {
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

    String get(String path) {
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
    String getForAccount(String path) {
        return get(path);
    }

    /** 发送 JSON 命令并保留错误响应体，便于面板显示后端给出的原因。 */
    String postJsonForAccount(String path, String body) {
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

    // ── 忙时插话 / 停止 / 继续 —— 实现见 TuiBusyInput ──

    boolean commandWhileBusy(Terminal t, String line) {
        return busy.commandWhileBusy(t, line);
    }

    boolean isShiftEnter(Terminal t) throws Exception {
        return busy.isShiftEnter(t);
    }

    /** ESC 之后的字节是否构成 Shift+Enter（实现见 TuiBusyInput；测试直接引用）。 */
    static boolean shiftEnterSequence(String afterEsc) {
        return TuiBusyInput.shiftEnterSequence(afterEsc);
    }

    void steerServer(Terminal t, String message) {
        busy.steerServer(t, message);
    }

    void submitWhileBusy(Terminal t, String message) {
        busy.submitWhileBusy(t, message);
    }

    boolean interruptServer(Terminal t) {
        return busy.interruptServer(t);
    }

    int continueQueue(Terminal t) {
        return busy.continueQueue(t);
    }

    int continueQueue(Terminal t, String sessionId) {
        return busy.continueQueue(t, sessionId);
    }

    /** 排队闸登记（集合归 TuiTurnStream 所有，这里只转发）。 */
    void queueGate(TuiTurnStream.TurnGate gate) {
        turnStream.queueGate(gate);
    }

    void dropGate(TuiTurnStream.TurnGate gate) {
        turnStream.dropGate(gate);
    }

    void clearQueuedTurns() {
        turnStream.clearQueue();
    }


    /** 所有 TUI 请求都带账户头；否则 --account 只对报告生效。 */
    HttpRequest.Builder request(String path) {
        var b = HttpRequest.newBuilder(URI.create(base + path));
        if (account != null && !account.isBlank()) {
            b.header("X-JJ-Account", account);
        }
        return b;
    }

    static String encode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    boolean post(Terminal t, String path) {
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

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "");
    }
}
