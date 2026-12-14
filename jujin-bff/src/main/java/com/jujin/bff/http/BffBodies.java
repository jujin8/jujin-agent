package com.jujin.bff.http;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * BFF 请求体读取器：所有入口统一限制大小，避免 {@code readAllBytes()} 被超大请求拖爆内存。
 *
 * <p>上限取系统属性/环境变量 {@value #MAX_BYTES_KEY}，默认 {@link #DEFAULT_MAX_BYTES}（1 MiB）。
 * 超限抛 {@link TooLarge}，由路由层统一回 413，不落到业务/上游。
 */
public final class BffBodies {

    public static final String MAX_BYTES_KEY = "BFF_MAX_REQUEST_BYTES";
    public static final int DEFAULT_MAX_BYTES = 1024 * 1024;

    private BffBodies() {}

    /** 请求体超过上限；路由层转 413 PAYLOAD_TOO_LARGE。 */
    public static final class TooLarge extends RuntimeException {
        public TooLarge(int limit) {
            super("请求体超过上限 " + limit + " 字节");
        }
    }

    public static int maxBytes() {
        String raw = System.getProperty(MAX_BYTES_KEY);
        if (raw == null || raw.isBlank()) raw = System.getenv(MAX_BYTES_KEY);
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_BYTES;
        try {
            int value = Integer.parseInt(raw.strip());
            return value > 0 ? value : DEFAULT_MAX_BYTES;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_BYTES;
        }
    }

    /** 读取 UTF-8 请求体；Content-Length 先行拒绝，再按上限+1 读取，绝不读全量。 */
    public static String readUtf8(HttpExchange exchange) throws IOException {
        return readUtf8(exchange, maxBytes());
    }

    public static String readUtf8(HttpExchange exchange, int maxBytes) throws IOException {
        int limit = Math.max(1, maxBytes);
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared.strip()) > limit) throw new TooLarge(limit);
            } catch (NumberFormatException ignored) {
                // 非法 Content-Length 交给实际读取判定
            }
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new TooLarge(limit);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
