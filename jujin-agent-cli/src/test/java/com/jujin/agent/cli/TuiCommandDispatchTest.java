package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** 命令分发层回归：每条命令都要真的走到对应端点，而不是只在面板测试里成立。 */
class TuiCommandDispatchTest {

    private HttpServer server;
    private final List<String> seen = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void endpoint(String path, String body) {
        server.createContext(path, exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** JLine 在无 TTY 环境仍可能写终端能力查询序列；断言前去掉 CSI/OSC。 */
    private static String plain(String s) {
        return s.replaceAll("\033\\[[0-?]*[ -/]*[@-~]", "")
            .replace("\r", "");
    }

    private static String run(TuiMain tui, String... commands) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder().dumb(true)
                .streams(InputStream.nullInputStream(), out).build()) {
            for (String command : commands) {
                assertTrue(tui.command(command, t, null), command);
            }
            t.writer().flush();
            // JLine 的 PTY output pump 是独立线程；立即 close 会截断尾部输出。
            Thread.sleep(150);
        }
        return plain(out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void reportCalibrateExportModelAndDataUseRealEndpoints() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint("/api/metrics/llm", """
            {"requests":7,"promptTokens":100,"completionTokens":20,"cacheHitRate":0.5,
             "cacheHitTokens":50,"cacheMissTokens":50,"avgFirstTokenMs":120,
             "maxFirstTokenMs":200,"byModel":{"mimo":7}}""");
        endpoint("/api/metrics/channels", """
            {"observed":[{"host":"eastmoney","ratePerSecond":1,"requests":3,
             "status429":1,"status403":0,"avgMillis":20}]}""");
        endpoint("/api/ledger/stats", """
            {"account":"alice","totalRows":2,"excludedRows":0,"directionalTotal":2,
             "unknownConfidenceRows":0,"qualityCounts":{"OK":2},"byStrategy":[],
             "byHorizon":[],"calibration":[],"notes":[]}""");
        endpoint("/api/ledger/pending", "{\"count\":0,\"pending\":[]}");
        endpoint("/api/commands/refresh_calibration", """
            {"command":"refresh_calibration","status":"OK","message":"校准已刷新",
             "data":{"calibration":[]}}""");
        endpoint("/api/commands/export_accuracy_report", """
            {"command":"export_accuracy_report","status":"OK","message":"导出完成",
             "data":{"content":"# report","filename":"tui-command-dispatch-report.md"}}""");
        endpoint("/api/backtest/cancel", "{\"cancelled\":true}");
        server.start();

        var out = run(new TuiMain(base(), "alice", "s1"),
            "/model", "/data", "/report diagnosis", "/calibrate backtest",
            "/export diagnosis", "/bt cancel bt1");

        assertTrue(out.contains("请求 7 次"), out);
        assertTrue(out.contains("eastmoney"), out);
        assertTrue(out.contains("校准已刷新"), out);
        assertTrue(out.contains("报告已导出"), out);
        assertTrue(out.contains("已提交取消 bt1"), out);
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/ledger/stats?source=diagnosis")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/ledger/pending")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("POST /api/commands/refresh_calibration")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("POST /api/commands/export_accuracy_report")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/backtest/cancel?runId=bt1")), seen.toString());
        Path exported = Path.of("tui-command-dispatch-report.md").toAbsolutePath();
        try {
            assertTrue(Files.exists(exported), "导出命令必须真的写文件: " + exported);
            assertEquals("# report", Files.readString(exported));
        } finally {
            Files.deleteIfExists(exported);
        }
    }

    @Test
    void statusHistorySessionsUseAndNewUpdateSessionAndCache() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint("/api/sessions/s1/status", """
            {"sessionId":"s1","turnState":"IDLE","live":true,"running":false,
             "awaitingApproval":false,"questionCount":0,"queued":0,"inflight":0,
             "steerPending":0,"queuePaused":false,"queueFull":false,
             "canAccept":true,"admission":"ACCEPT"}""");
        endpoint("/api/chat/history", """
            {"sessions":[{"sessionId":"s1","turnState":"IDLE",
             "updatedAt":"2026-11-18T07:00:00Z","visible":true,"messageCount":2,
             "messages":[{"role":"user","content":"你好","turnId":"t1"},
                          {"role":"assistant","content":"收到","turnId":"t1"}]}]}""");
        endpoint("/api/sessions", """
            {"sessions":[{"id":"main","updatedAt":"2026-11-18T07:00:00Z",
              "turnState":"IDLE","visible":true,"live":false,"queued":0,
              "queuePaused":false,"awaitingMs":-1,"stalled":false},
             {"id":"s1","updatedAt":"2026-11-18T07:01:00Z",
              "turnState":"IDLE","visible":true,"live":true,"queued":0,
              "queuePaused":false,"awaitingMs":-1,"stalled":false}]}""");
        server.start();

        var tui = new TuiMain(base(), "alice", "s1");
        var out = run(tui, "/status s1", "/history s1", "/sessions", "/use s1", "/new tui-new");

        assertTrue(out.contains("会话 s1"), out);
        assertTrue(out.contains("历史 · 会话 s1"), out);
        assertTrue(out.contains("已切换到会话 s1"), out);
        assertTrue(out.contains("新会话 tui-new"), out);
        assertEquals("tui-new", tui.sessionId());
        assertTrue(tui.completer().completions("/use ").contains("s1"),
            "列表刷新后新 id 必须进入补全缓存");
        assertTrue(tui.completer().completions("/use ").contains("tui-new"),
            "新会话必须能补全");
    }

    @Test
    void scheduleCommandsResumeRunsAndRefreshCompletion() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint("/api/schedules", """
            {"schedules":[{"id":"sch-1","name":"简报","cron":"0 9 * * *",
             "paused":false,"nextFireAt":"2026-11-19T01:00:00Z","lastFiredAt":null,
             "lastStatus":null,"lastError":null}]}""");
        endpoint("/api/schedules/sch-1/resume", "{\"resumed\":true}");
        endpoint("/api/schedules/sch-1/pause", "{\"paused\":true}");
        endpoint("/api/schedules/sch-1/run", "{\"started\":true}");
        endpoint("/api/schedules/sch-1/runs", """
            {"scheduleId":"sch-1","runs":[{"firedAt":"2026-11-18T01:00:00Z",
             "ok":true,"result":"简报已生成"}]}""");
        server.start();

        var tui = new TuiMain(base(), "alice", "s1");
        var out = run(tui, "/sched", "/sched resume sch-1", "/sched pause sch-1",
            "/sched run sch-1", "/sched runs sch-1");

        assertTrue(out.contains("sch-1"), out);
        assertTrue(out.contains("已恢复定时任务 sch-1"), out);
        assertTrue(out.contains("已暂停定时任务 sch-1"), out);
        assertTrue(out.contains("已提交手动运行 sch-1"), out);
        assertTrue(out.contains("定时任务运行历史"), out);
        assertTrue(tui.completer().completions("/sched pause ").contains("sch-1"),
            "/sched 列表刷新后 id 必须能补全");
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/schedules/sch-1/resume")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/schedules/sch-1/pause")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/schedules/sch-1/run")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.contains("/api/schedules/sch-1/runs")), seen.toString());
    }

    @Test
    void helpClearAndQuitKeepTheirTerminalContract() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder().dumb(true)
                .streams(InputStream.nullInputStream(), out).build()) {
            var tui = new TuiMain("http://127.0.0.1:1", "alice", "s1");
            assertTrue(tui.command("/help", t, null));
            assertTrue(tui.command("/clear", t, null));
            assertFalse(tui.command("/quit", t, null), "/quit 必须让主循环退出");
            t.writer().flush();
            Thread.sleep(150);
        }
        String raw = out.toString(StandardCharsets.UTF_8);
        String text = plain(raw);
        assertTrue(text.contains("/sched"), text);
        assertTrue(text.contains("/run"), text);
        assertTrue(raw.contains("\u001b[2J"), "清屏必须发 ANSI clear 序列");
    }

}
