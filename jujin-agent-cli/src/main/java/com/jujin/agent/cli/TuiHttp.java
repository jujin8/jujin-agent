package com.jujin.agent.cli;

import org.jline.terminal.Terminal;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * TUI 的 HTTP 小工具 —— 连接一个后端、统一带账户头、错误一律转成可读文本。
 *
 * <p>从 {@link TuiMain} 抽出。这里的两个约定影响所有命令：
 * <ul>
 *   <li>所有请求都带 {@code X-JJ-Account}（否则 {@code --account} 只对报告生效）；</li>
 *   <li>读失败返回 null、写失败返回带 {@code status:FAILED} 的 JSON —— 面板据此排版，
 *       调用方不需要各自 try/catch。</li>
 * </ul>
 */
final class TuiHttp {

    private final String base;
    private final String account;
    private final HttpClient http;

    TuiHttp(String base, String account, HttpClient http) {
        this.base = base;
        this.account = account;
        this.http = http;
    }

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

    /** GET 保留状态码/错误体：setup 需要区分 404（不适用）与网络失败。 */
    Result getWithStatus(String path, Duration timeout) {
        try {
            var b = request(path).timeout(timeout).GET();
            var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Result(resp.statusCode(), resp.body());
        } catch (Exception e) {
            return new Result(-1, null);
        }
    }

    /** 发送 JSON 并保留状态码/错误体；timeout 由调用方决定（setup 测试可能 20~25s）。 */
    Result sendJson(String method, String path, String body, Duration timeout) {
        try {
            var pub = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
            var b = request(path)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("X-JJ-Command-Origin", "tui")
                .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .method(method, pub);
            var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Result(resp.statusCode(), resp.body());
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new Result(-1, why);
        }
    }

    record Result(int status, String body) {
        boolean ok() { return status / 100 == 2; }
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
            return "{\"status\":\"FAILED\",\"message\":\"" + TuiMain.esc(why) + "\"}";
        }
    }

    /** 所有 TUI 请求都带账户头；否则 --account 只对报告生效。 */
    HttpRequest.Builder request(String path) {
        var b = HttpRequest.newBuilder(URI.create(base + path));
        if (account != null && !account.isBlank()) {
            b.header("X-JJ-Account", account);
        }
        return b;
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
}
