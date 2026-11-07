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
 *   java -cp ... com.jujin.agent.cli.TuiMain [--base http://127.0.0.1:8080] [--account local]
 * </pre>
 * 命令：`/quit` `/help` `/clear`。其余内容作为对话提交。
 */
public final class TuiMain {

    private final String base;
    private final String account;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();
    /** SSE 客户端要用**同一个 base**：默认构造落在 8080，而 TUI 可能连 18099（踩过）。 */
    private final SessionEventClient events;
    private final AtomicBoolean streaming = new AtomicBoolean(false);

    TuiMain(String base, String account) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.account = account;
        this.events = new SessionEventClient(this.base);
    }

    public static void main(String[] args) throws Exception {
        String base = CliConfig.DEFAULT_BASE.replace("/api", "");
        String account = "local";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base" -> base = args[++i];
                case "--account" -> account = args[++i];
                case "--help", "-h" -> {
                    System.out.println("用法: tui [--base http://127.0.0.1:8080] [--account local]");
                    return;
                }
                default -> { }
            }
        }
        new TuiMain(base, account).run();
    }

    void run() throws Exception {
        if (!healthy()) {
            System.out.println("✗ 连不上 " + base + " —— 先启动 agent（或跑一次 bootstrap）");
            System.out.println("  启动后重试：jujin-agent tui --base " + base);
            return;
        }
        try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
            LineReader reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_FILE, historyFile())
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();

            printStatus(terminal);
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
                    if (!command(line, terminal)) return;
                } else {
                    ask(line, terminal);
                }
                printStatus(terminal);
            }
        }
    }

    // ── 命令 ────────────────────────────────────────────────

    /** @return false = 退出 */
    private boolean command(String line, Terminal t) {
        String[] p = line.split("\\s+", 2);
        switch (p[0]) {
            case "/quit", "/exit", "/q" -> {
                return false;
            }
            case "/help", "/?" -> {
                t.writer().println("""
                    命令：
                      /quit            退出（或 Ctrl+D）
                      /clear           清屏
                      /brief           今日收盘简报（走对话，工具取数）
                      /diag <代码> [full]  诊断（默认 light；full=含辩论，慢）
                      /bt [策略] [起] [止]  回测 + 进度
                      /model           LLM 用量与缓存命中
                      /data            渠道限流与压力
                      /sched           定时任务列表
                      /help            本帮助
                    其余输入直接作为对话提交；流式输出期间 Ctrl+C 可中断。""");
                t.writer().flush();
            }
            case "/clear" -> {
                t.writer().print("\u001b[2J\u001b[H");
                t.writer().flush();
            }
            case "/brief" -> ask("出一份今天的收盘简报（用 get_daily_briefing，别自己编数字）", t);
            case "/diag" -> diagnose(p.length > 1 ? p[1].strip() : "", t);
            case "/bt" -> backtest(p.length > 1 ? p[1].strip() : "", t);
            case "/model" -> printLlm(t);
            case "/data" -> printDataCoverage(t);
            case "/sched" -> printSchedules(t);
            default -> {
                t.writer().println("未知命令 " + p[0] + "（/help 看列表）");
                t.writer().flush();
            }
        }
        return true;
    }

    // ── 对话 ────────────────────────────────────────────────

    private void ask(String message, Terminal t) {
        String sessionId;
        long submittedAt = System.currentTimeMillis();
        try {
            var body = "{\"message\":\"" + esc(message) + "\"}";
            var req = HttpRequest.newBuilder(URI.create(base + "/api/chat/async"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 429) {
                t.writer().println("⚠ 上一轮还在跑，稍后再试（或 Ctrl+C 中断）");
                t.writer().flush();
                return;
            }
            if (resp.statusCode() / 100 != 2) {
                t.writer().println("✗ 提交失败：HTTP " + resp.statusCode());
                t.writer().flush();
                return;
            }
            sessionId = extractSessionId(resp.body());
            if (sessionId == null) {
                t.writer().println("✗ 服务端没有返回 sessionId");
                t.writer().flush();
                return;
            }
        } catch (Exception e) {
            t.writer().println("✗ 提交失败：" + e.getMessage());
            t.writer().flush();
            return;
        }

        streaming.set(true);
        // Ctrl+C 中断：单开一个线程等按键，收到就标记并断流
        var stopper = Thread.ofVirtual().start(() -> {
            try {
                while (streaming.get()) {
                    int c = t.reader().read(200);
                    if (c == 3) {                 // Ctrl+C
                        streaming.set(false);
                        t.writer().println("\n⏹ 已中断（服务端可能仍跑完，但不再等待）");
                        t.writer().flush();
                        return;
                    }
                }
            } catch (Exception ignored) { }
        });

        try {
            // 中断走 Options.stop（而不是回调抛异常）：抛异常会被重连逻辑当成网络故障去重试
            // stop 的语义是"**该停了吗**"——传 streaming::get 会在开始就立刻返回（踩过）
            var options = new SessionEventClient.Options(
                0, 2, 500, seq -> { }, () -> !streaming.get());
            var atLineStart = new AtomicBoolean(true);
            events.stream(account, sessionId, options, frame -> {
                // 历史回放过滤：从 seq 0 订阅会重放旧轮（实测把"思考中"打了三次）
                if (frame.at() > 0 && frame.at() < submittedAt - 500) return;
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
                // 本轮结束：停止订阅（stop 返回 false → stream 退出）
                if ("finished".equals(frame.type())) streaming.set(false);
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
        String title = String.format("%s · %s · %s    ⏎ 发送  / 命令  Ctrl+C 中断",
            online, account, llm);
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

    private void printSchedules(Terminal t) {
        for (String line : TuiPanels.schedules(get("/api/schedules"))) {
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
    private void diagnose(String args, Terminal t) {
        // 默认 light：21 节点跳过辩论（full 要 30 节点、5~10 分钟、多次 LLM）。
        // 想看完整辩论必须显式要 —— 默认值应该是"便宜的那个"。
        String[] a = args.isBlank() ? new String[0] : args.split("\\s+");
        String code = a.length > 0 ? a[0] : "";
        String mode = a.length > 1 && "full".equalsIgnoreCase(a[1]) ? "full" : "light";
        if (code.isBlank()) {
            t.writer().println("用法：/diag 600519 [light|full]（默认 light）");
            t.writer().flush();
            return;
        }
        var diag = new TuiDiagnosis();
        boolean tty = Tty.isInteractive();
        t.writer().println("⏺ 诊断 " + code + "（" + mode + "）…");
        t.writer().flush();
        try {
            sse(base + "/api/analysis/" + code + "/stream?mode=" + mode, data -> {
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
                            Double pos = extra.getDouble("position");
                            diag.onResult(d, c == null ? -1 : c, pos == null ? -1 : pos);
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
        String strategy = a.length > 0 ? a[0] : "momentum";
        String start = a.length > 1 ? a[1] : "2024-01-01";
        String end = a.length > 2 ? a[2] : java.time.LocalDate.now().toString();
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/api/backtest/run?strategy="
                    + strategy + "&start=" + start + "&end=" + end))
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

    /** 回测结果摘要：只取几个能判断好坏的数（不打印整份 JSON）。 */
    private String summarizeBacktest(String json) {
        var sb = new StringBuilder("─ 回测结果：");
        for (String k : new String[]{"totalReturn", "annualReturn", "sharpe", "maxDrawdown", "winRate", "tradeCount"}) {
            String v = firstMatch(json, "\"" + k + "\"\\s*:\\s*([-0-9.eE]+)");
            if (v != null) sb.append(' ').append(k).append('=').append(v);
        }
        return sb.length() > 7 ? sb.toString() : "─ 回测完成（结果字段未识别）";
    }

    private void printLlm(Terminal t) {
        for (String line : com.jujin.agent.cli.TuiPanels.llm(get("/api/metrics/llm"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** 逐行读 SSE（`data: {json}`），每帧回调一次。 */
    void sse(String url, java.util.function.Consumer<String> onData) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMinutes(30)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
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
            var req = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(5)).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() / 100 == 2 ? resp.body() : null;
        } catch (Exception e) {
            return null;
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
