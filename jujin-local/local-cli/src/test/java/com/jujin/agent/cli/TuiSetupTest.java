package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.jline.terminal.Terminal;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TuiSetupTest {

    private static void json(com.sun.net.httpserver.HttpExchange ex, int code, String body)
            throws java.io.IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }
    }

    private record Stub(HttpServer server, AtomicInteger saved, AtomicReference<String> putBody,
                        AtomicInteger backfillStarts) implements AutoCloseable {
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        @Override public void close() { server.stop(0); }
    }

    private static Stub stub(boolean testOk) throws Exception {
        return stub(testOk, """
            {"available":true,"profile":"local","accountId":"local",
             "llm":{"configured":false,"keySource":"missing",
               "baseUrl":"https://api.deepseek.com/v1",
               "fastModel":"fast-1","deepModel":"deep-1",
               "attention":"unverified",
               "health":{"status":"UNKNOWN","latencyMs":0,"detail":"尚未探测"}},
             "data":{"backfill":{"status":"idle","running":false,"percent":0},
               "quote":{"codes":0,"latest":null},"stockIndexCodes":0},
             "setupRequired":true,"nextStep":"CONFIGURE_LLM"}
            """);
    }

    private static Stub stub(boolean testOk, String statusJson) throws Exception {
        var saved = new AtomicInteger();
        var putBody = new AtomicReference<>("");
        var starts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/healthz", ex -> json(ex, 200, "{\"status\":\"ok\"}"));
        server.createContext("/api/setup/status", ex -> json(ex, 200, statusJson));
        server.createContext("/api/setup/llm/test", ex -> json(ex, 200, testOk ? """
            {"ok":true,"message":"ok","checks":[
              {"tier":"fast","model":"fast-1","ok":true,"httpStatus":200,
               "latencyMs":1,"message":"ok"},
              {"tier":"deep","model":"deep-1","ok":true,"httpStatus":200,
               "latencyMs":1,"message":"ok"}]}
            """ : """
            {"ok":false,"message":"bad","checks":[
              {"tier":"fast","model":"fast-1","ok":false,"httpStatus":401,
               "latencyMs":1,"message":"HTTP 401"}]}
            """));
        server.createContext("/api/settings/keys", ex -> {
            saved.incrementAndGet();
            putBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            json(ex, 200, "{\"saved\":true,\"restartRequired\":false}");
        });
        server.createContext("/api/data/backfill/progress", ex -> json(ex, 200, """
            {"status":"running","percent":12,"windows":[
              {"start":"2024-06-01","end":"2026-06-01","status":"running"}]}
            """));
        server.createContext("/api/data/backfill", ex -> {
            if ("POST".equals(ex.getRequestMethod())) starts.incrementAndGet();
            json(ex, 200, "{\"status\":\"running\"}");
        });
        server.start();
        return new Stub(server, saved, putBody, starts);
    }

    /** TuiSetup 只需要 writer()；不碰真实终端，避免 PTY 泵在 CI 里丢输出。 */
    private static Terminal terminal(StringWriter out) {
        var writer = new PrintWriter(out, true);
        return (Terminal) java.lang.reflect.Proxy.newProxyInstance(
            Terminal.class.getClassLoader(), new Class<?>[]{Terminal.class},
            (p, m, a) -> switch (m.getName()) {
                case "writer" -> writer;
                case "getType" -> "dumb";
                case "toString" -> "FakeTerminal";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }

    @Test
    void successfulTestSavesAccountScopeAndMasksTheKeyPrompt() throws Exception {
        try (var stub = stub(true); var out = new StringWriter();
             var t = terminal(out)) {
            var main = new TuiMain(stub.base(), "local");
            List<Boolean> secretFlags = new ArrayList<>();
            TuiSetup.Prompter prompts = (label, secret) -> {
                secretFlags.add(secret);
                if (label.contains("网关")) return "";
                if (label.contains("快速")) return "";
                if (label.contains("深度")) return "";
                return "key-123";
            };

            main.setup().run(t, prompts);

            assertEquals(1, stub.saved().get());
            assertEquals(List.of(false, false, false, true), secretFlags,
                "只有 API Key 走 masked 输入");
            assertTrue(stub.putBody().get().contains("\"scope\":\"account\""));
            assertTrue(stub.putBody().get().contains("key-123"));
            assertTrue(stub.putBody().get().contains("\"clear\":[\"LLM_BACKUP_URL\"]"),
                "换网关保存时必须清掉旧备用网关：" + stub.putBody().get());
            assertTrue(out.toString().contains("已保存"));
        }
    }

    @Test
    void failedTestDoesNotSave() throws Exception {
        try (var stub = stub(false); var out = new StringWriter();
             var t = terminal(out)) {
            var main = new TuiMain(stub.base(), "local");
            TuiSetup.Prompter prompts = (label, secret) -> label.contains("Key") ? "bad" : "";

            main.setup().run(t, prompts);

            assertEquals(0, stub.saved().get());
            assertTrue(out.toString().contains("未保存"),
                out.toString());
            assertFalse(out.toString().contains("bad"), "key 不能出现在输出里：" + out);
        }
    }

    @Test
    void dataBackfillPrintsProgressAndStarts() throws Exception {
        try (var stub = stub(true); var out = new StringWriter();
             var t = terminal(out)) {
            var main = new TuiMain(stub.base(), "local");

            main.setup().dataBackfill(t, "");
            assertTrue(out.toString().contains("12%"),
                out.toString());
            main.setup().dataBackfill(t, "start");

            assertEquals(1, stub.backfillStarts().get());
        }
    }

    private static String configuredStatus(String health, String attention) {
        return """
            {"available":true,"profile":"local","accountId":"local",
             "llm":{"configured":true,"keySource":"account",
               "baseUrl":"https://api.example.com/v1",
               "fastModel":"fast-1","deepModel":"deep-1",
               "attention":"%s",
               "health":{"status":"%s","latencyMs":12,"detail":"probe"}},
             "data":{"backfill":{"status":"idle","running":false,"percent":0},
               "quote":{"codes":1,"latest":"2026-12-09"},"stockIndexCodes":1},
             "setupRequired":false,"nextStep":"VERIFY_LLM"}
            """.formatted(attention, health);
    }

    @Test
    void startupHintSaysReadyWhenGatewayReadyEvenIfUnverified() throws Exception {
        try (var stub = stub(true, configuredStatus("READY", "unverified"));
             var out = new StringWriter(); var t = terminal(out)) {
            new TuiMain(stub.base(), "local").setup().printHint(t);

            String text = out.toString();
            assertTrue(text.contains("模型就绪"), text);
            assertFalse(text.contains("模型未就绪"), text);
            assertTrue(text.contains("未做完整验证"), text);
        }
    }

    @Test
    void startupHintNamesMissingKey() throws Exception {
        try (var stub = stub(true); var out = new StringWriter(); var t = terminal(out)) {
            new TuiMain(stub.base(), "local").setup().printHint(t);

            String text = out.toString();
            assertTrue(text.contains("模型未就绪"), text);
            assertTrue(text.contains("缺少 API Key"), text);
            assertTrue(text.contains("/setup"), text);
        }
    }

    @Test
    void startupHintReportsInvalidKey() throws Exception {
        try (var stub = stub(true, configuredStatus("INVALID_KEY", "invalid_key"));
             var out = new StringWriter(); var t = terminal(out)) {
            new TuiMain(stub.base(), "local").setup().printHint(t);

            String text = out.toString();
            assertTrue(text.contains("模型未就绪"), text);
            assertTrue(text.contains("API Key 无效"), text);
        }
    }

    @Test
    void statusBarShowsReadyForHealthyUnverified() throws Exception {
        try (var stub = stub(true, configuredStatus("READY", "unverified"));
             var out = new StringWriter(); var t = terminal(out)) {
            var main = new TuiMain(stub.base(), "local");
            main.setup().printHint(t);
            main.printStatus(t);

            String text = out.toString();
            assertTrue(text.contains("LLM ✓"), text);
            assertFalse(text.contains("unverified"), text);
        }
    }

    @Test
    void completionsIncludeSetupAndDataBackfill() {
        assertTrue(TuiCompleter.suggestions("/set").contains("/setup"));
        assertTrue(TuiCompleter.suggestions("/data-b").contains("/data-backfill"));
        assertTrue(TuiCompleter.suggestions("/data-backfill st").contains("start"));
    }
}
