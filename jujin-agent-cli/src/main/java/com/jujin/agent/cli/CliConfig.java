package com.jujin.agent.cli;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * 客户端配置 —— 后端地址与共享 HttpClient。
 *
 * <p>独立成类的原因：客户端库（{@link SessionEventClient}）与将来的 TUI 入口
 * 都要读同一个后端地址 —— 不该让它们依赖某个具体命令类。
 *
 * <p><b>base URL 语义</b>：值形如 {@code http://localhost:8080/api}（**含 {@code /api} 前缀**），
 * 因为所有端点都是 {@code /api/...}。环境变量名保留 {@code FA_API_URL} ——
 * 已有部署脚本与环境配置指向它，为一个改名去动部署不值得。
 */
public final class CliConfig {

    /** 默认后端地址。 */
    public static final String DEFAULT_BASE = "http://localhost:8080/api";

    private static volatile String apiBase =
        System.getenv().getOrDefault("FA_API_URL", DEFAULT_BASE);

    /** 共享 HttpClient（连接池复用）。 */
    public static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private CliConfig() {}

    /** 当前后端地址（含 {@code /api}）。 */
    public static String apiBase() {
        return apiBase;
    }

    /** 覆盖后端地址（`-u/--url`）。 */
    public static void apiBase(String base) {
        if (base == null || base.isBlank()) return;
        String b = base.strip();
        apiBase = b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    }

    /** 人读的"后端根"（去掉 {@code /api}）—— 报错信息用。 */
    public static String serverRoot() {
        return apiBase.replace("/api", "");
    }

    /** 供客户端库拼路径：{@code path} 以 {@code /} 开头。 */
    public static String url(String path) {
        return apiBase + path;
    }
}
