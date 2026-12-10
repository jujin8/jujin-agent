package com.jujin.agent.cli;

import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * TUI 的 REPL —— 读一行、分发、再读下一行。
 *
 * <p>从 {@link TuiMain} 抽出。循环本身只有几行，值得单独成类的是它承载的两条契约：
 * <ul>
 *   <li>Ctrl+C 清空当前输入行、Ctrl+D 退出（不能把半行当成一条命令）；</li>
 *   <li>每条命令之后重画状态栏 —— 状态只依赖服务端，轮询点在循环里而不是各命令里。</li>
 * </ul>
 * 命令分发（斜杠命令表）也在这里：它是"一行输入怎么变成动作"的同一件事。
 */
final class TuiRepl {

    private final TuiMain owner;

    TuiRepl(TuiMain owner) {
        this.owner = owner;
    }

    void run() throws Exception {
        if (!owner.healthy()) {
            System.out.println("✗ 连不上 " + owner.base() + " —— 先启动 agent（或跑一次 bootstrap）");
            System.out.println("  启动后重试：jujin-agent tui --base " + owner.base());
            return;
        }
        // 动态 id 缓存放后台刷新：/api/sessions 慢不能拖住第一个提示符。
        Thread.ofVirtual().name("tui-completion-refresh").start(owner::refreshCompletionIds);
        try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
            LineReader reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_FILE, historyFile())
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .completer(owner.completer())
                .build();

            owner.setup().printHint(terminal);
            owner.printStatus(terminal);
            owner.printPendingOnStart(terminal);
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
                    owner.ask(line, terminal, reader);
                }
                owner.printStatus(terminal);
            }
        }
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
                      /setup           连接大模型（首启向导，key 不回显）
                      /data-backfill [start|stop] 市场数据回填进度/开始/暂停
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
            case "/brief" -> owner.ask("出一份今天的收盘简报（用 get_daily_briefing，别自己编数字）", t, reader);
            case "/diag" -> owner.diagnose(p.length > 1 ? p[1].strip() : "", t);
            case "/bt" -> owner.backtest(p.length > 1 ? p[1].strip() : "", t);
            case "/stop" -> {
                if (owner.interruptServer(t)) {
                    t.writer().println("⏹ 已请求停止（队列已暂停；/continue 继续发送）");
                }
                t.writer().flush();
            }
            case "/continue" -> owner.continueAndFollow(t,
                p.length > 1 ? p[1].strip() : owner.sessionId(), reader);
            case "/report", "/accuracy" -> owner.printAccuracy(t,
                p.length > 1 ? p[1].strip() : null);
            case "/backfill" -> owner.runBackfill(t, reader);
            case "/calibrate" -> owner.runCalibration(t, p.length > 1 ? p[1].strip() : null);
            case "/export" -> owner.exportAccuracyReport(t, p.length > 1 ? p[1].strip() : null);
            case "/audit" -> owner.printAudit(t, p.length > 1 ? p[1].strip() : null);
            case "/model" -> owner.printLlm(t);
            case "/setup" -> owner.setup().run(t, (label, secret) ->
                reader == null ? null
                    : secret ? reader.readLine(label, '*') : reader.readLine(label));
            case "/data-backfill" -> owner.setup().dataBackfill(t,
                p.length > 1 ? p[1].strip() : "");
            case "/data" -> owner.printDataCoverage(t);
            case "/sessions" -> owner.sessions().printSessions(t);
            case "/approvals" -> owner.approvals().approvalsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/approve" -> owner.approvals().approveCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/deny" -> owner.approvals().denyCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/questions" -> owner.questionsCommand(t,
                p.length > 1 ? p[1].strip() : "");
            case "/use" -> owner.sessions().useSession(t, p.length > 1 ? p[1].strip() : "");
            case "/new" -> owner.sessions().newSession(t, p.length > 1 ? p[1].strip() : "");
            case "/status" -> owner.sessions().printSessionStatus(t, p.length > 1 ? p[1].strip() : owner.sessionId());
            case "/history" -> owner.sessions().printHistory(t, p.length > 1 ? p[1].strip() : owner.sessionId());
            case "/run" -> owner.runCommand(t, p.length > 1 ? p[1].strip() : "");
            case "/run-cancel" -> owner.cancelRun(t, p.length > 1 ? p[1].strip() : "");
            case "/watch" -> owner.printWatch(t);
            case "/rewind" -> owner.rewind(t, p.length > 1 ? p[1].strip() : "", reader);
            case "/sched" -> {
                String arg = p.length > 1 ? p[1].strip() : "";
                if (arg.equals("resume") || arg.startsWith("resume ")) {
                    owner.schedules().resumeSchedule(t, arg.equals("resume") ? ""
                        : arg.substring("resume ".length()).strip());
                } else if (arg.equals("runs") || arg.startsWith("runs ")) {
                    owner.schedules().printScheduleRuns(t, arg.equals("runs") ? ""
                        : arg.substring("runs ".length()).strip());
                } else if (arg.equals("pause") || arg.startsWith("pause ")) {
                    owner.schedules().pauseSchedule(t, arg.equals("pause") ? ""
                        : arg.substring("pause ".length()).strip());
                } else if (arg.equals("run") || arg.startsWith("run ")) {
                    owner.schedules().runSchedule(t, arg.equals("run") ? ""
                        : arg.substring("run ".length()).strip());
                } else {
                    owner.schedules().printSchedules(t);
                }
            }
            default -> {
                t.writer().println("未知命令 " + p[0] + "（/help 看列表）");
                t.writer().flush();
            }
        }
        return true;
    }

    private Path historyFile() {
        Path p = Path.of(System.getProperty("user.home"), ".jujin-agent", "tui_history");
        try {
            Files.createDirectories(p.getParent());
            if (!Files.exists(p)) Files.createFile(p);
            // JLine 在文件权限对其他用户可读时会打 WARN（并污染启动首屏）。
            // 历史里可能有持仓/账户信息，统一收成 600；非 POSIX 文件系统忽略。
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
        } catch (IOException ignored) { }
        return p;
    }
}
