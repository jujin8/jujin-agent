package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * 会话事件流客户端 —— TUI 拿到实时进度的**唯一途径**。
 *
 * <p><b>为什么它必须存在</b>：请求-响应式调用拿不到过程。而 agent 的一次回复可能包含
 * 十几步（模型思考、工具调用、又一轮思考），全部憋到结束才显示等于"卡住" ——
 * 用户会以为程序挂了。
 *
 * <p><b>与 Web 完全对称</b>：调的是同一个端点 {@code GET /api/sessions/{id}/events?after=N}，
 * 解析的是同一个 {@code EventProtocol.Envelope}。所以这个类同时是
 * **TUI 的进度通道**与**Web API 的完整性验证**（TUI 能看到的，Web 一定能看到）。
 *
 * <p><b>续传靠 seq</b>：SSE 帧的 {@code id} 就是 seq，本类把它回传给调用方
 * （{@link Options#onSeq}）。断线后带 {@code after=最后收到的 seq} 重连即可，
 * 不需要额外的本地游标文件。
 *
 * <p><b>不做什么</b>：不认识业务语义 —— 只把帧解析成 Envelope 交给调用方。
 * 任何"这个事件意味着要不要加仓"的判断都不属于客户端。
 */
public final class SessionEventClient {

    /** 重连策略。 */
    public record Options(long after, int maxReconnects, long reconnectDelayMs,
                          LongConsumer onSeq, BooleanSupplier stop) {
        public static Options fromStart() {
            return new Options(0, 3, 500, seq -> { }, () -> false);
        }
    }

    /** 一帧（`type`/`data` 已解析）。 */
    public record Frame(int version, long seq, String type, long at, Map<String, Object> data) {
        /** 是否为"服务端让你重连"的信号。 */
        public boolean isResync() {
            return "resync".equals(type);
        }
    }

    private final String baseUrl;
    private final HttpClient http;

    /** 用 {@link CliConfig} 的地址与共享连接池（TUI 正常路径）。 */
    public SessionEventClient() {
        this(CliConfig.apiBase(), CliConfig.HTTP);
    }

    public SessionEventClient(String baseUrl) {
        this(baseUrl, HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5))
            .build());
    }

    public SessionEventClient(String baseUrl, HttpClient shared) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = shared;
    }

    /**
     * 订阅事件流（**阻塞**，直到流关闭或被 {@link Options#stop} 叫停）。
     *
     * <p>调用方通常放在后台线程；渲染在主线程。
     *
     * @param accountId 账户（多账户分区，本地应用按当前账户）
     * @param sessionId 会话 id
     */
    public void stream(String accountId, String sessionId, Options options,
                       Consumer<Frame> onFrame) throws IOException, InterruptedException {
        Options opt = options == null ? Options.fromStart() : options;
        long after = opt.after();
        int attempts = 0;
        while (true) {
            if (opt.stop().getAsBoolean()) return;
            boolean clean;
            try {
                after = streamOnce(accountId, sessionId, after, opt, onFrame);
                clean = true;
            } catch (IOException e) {
                // 后端未起来/被断：fallback 的第一职责是**说清**，不是静默重试
                if (attempts >= opt.maxReconnects()) throw e;
                clean = false;
            }
            if (clean && opt.stop().getAsBoolean()) return;
            attempts++;
            if (attempts > opt.maxReconnects()) return;
            Thread.sleep(opt.reconnectDelayMs());
        }
    }

    /** 单次连接，返回最后收到的 seq（供续传）。 */
    private long streamOnce(String accountId, String sessionId, long after, Options opt,
                            Consumer<Frame> onFrame) throws IOException, InterruptedException {
        String url = baseUrl + "/api/sessions/" + encode(sessionId) + "/events?after=" + after;
        var request = HttpRequest.newBuilder(URI.create(url))
            .header("Accept", "text/event-stream");
        if (accountId != null && !accountId.isBlank()) {
            request.header("X-JJ-Account", accountId);
        }
        var req = request.GET().build();

        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            throw new IOException("事件流请求失败：HTTP " + resp.statusCode());
        }
        long last = after;
        try (var reader = new BufferedReader(
                new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            String data = null;
            while ((line = reader.readLine()) != null) {
                if (opt.stop().getAsBoolean()) return last;
                if (line.isEmpty()) {
                    // 一帧结束
                    if (data != null) {
                        var frame = parseFrame(data);
                        if (frame != null) {
                            last = Math.max(last, frame.seq());
                            opt.onSeq().accept(last);
                            onFrame.accept(frame);
                            // 回调可能已经收工（例如队列最后一轮结束）；立即返回，
                            // 否则空流的 readLine 会一直等到下一次心跳才解除阻塞。
                            if (opt.stop().getAsBoolean()) return last;
                        }
                        data = null;
                    }
                    continue;
                }
                if (line.startsWith(":")) continue;           // keep-alive ping
                if (line.startsWith("data:")) data = line.substring(5).strip();
                // id:/event:/retry: 不需要：seq 已在 data 里，且我们按 data 解析
            }
        }
        return last;
    }

    /**
     * 解析一帧 —— **纯函数，可离线测**。
     *
     * @return 解析失败返回 null（跳过该帧，不因一帧崩掉整条流）
     */
    public static Frame parseFrame(String data) {
        if (data == null || data.isBlank()) return null;
        try {
            var o = JsonUtils.parseObject(data);
            if (o == null) return null;
            int v = o.getInt("v") == null ? 1 : o.getInt("v");
            long seq = o.getLong("seq") == null ? 0 : o.getLong("seq");
            String type = o.getString("type");
            long at = o.getLong("at") == null ? 0 : o.getLong("at");
            var d = o.getObject("data");
            return new Frame(v, seq, type == null ? "unknown" : type, at,
                d == null ? Map.of() : d.toMap());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
