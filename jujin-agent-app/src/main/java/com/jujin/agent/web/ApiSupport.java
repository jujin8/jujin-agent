package com.jujin.agent.web;

import com.jujin.agent.analyst.ClientDisconnectedException;
import com.jujin.agent.analyst.DiagnosisEvent;
import com.jujin.agent.data.Market;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.sse.SseEmitter;

import java.time.LocalDate;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 统一 HTTP handler 辅助 — 参数解析与错误响应。
 *
 * <p>原散落在 {@code DataUtils}（数据模块）与各 handler 中的 HTTP 参数解析
 * 收敛于此，数据模块不再依赖 freeway-http。业务校验失败用 {@link ApiException}
 * 抛出，由全局 ErrorHandler 统一映射，不在 handler 内手写错误体。
 */
public final class ApiSupport {

    private static final Logger LOG = LoggerFactory.getLogger(ApiSupport.class);

    private ApiSupport() {}

    /** Read a path variable as a nullable string. */
    public static String pathVar(HttpContext ctx, String name) {
        return ctx.pathVar(name).orElse(null);
    }

    /** Read a query parameter as a nullable string. */
    public static String queryParam(HttpContext ctx, String name) {
        return ctx.queryParam(name).orElse(null);
    }

    /** Read a query parameter with a default value. */
    public static String queryParam(HttpContext ctx, String name, String def) {
        return ctx.queryParam(name).filter(v -> !v.isBlank()).orElse(def);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpContext ctx, String name, int def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    /** Parse double query parameter with default. */
    public static double dblParam(HttpContext ctx, String name, double def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Double.parseDouble(v); } catch (NumberFormatException e) { return def; }
    }

    /**
     * 解析市场枚举（路径/查询参数）— 无效值抛 400。
     *
     * <p>收敛全仓散落的 {@code Market.valueOf(...toUpperCase())} 裸调（非法 market 曾
     * 直接 500）。Locale.ROOT 避免土耳其语环境大小写误判。
     */
    public static Market marketParam(String raw) {
        if (raw == null || raw.isBlank()) throw badRequest("缺少 market 参数");
        try { return Market.valueOf(raw.strip().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw badRequest("无效市场: " + raw + "（可选 CN/US/HK）"); }
    }

    /**
     * JSON 体字段取字符串 — null 透传由调用方判空，非字符串类型抛 400
     *（旧实现 {@code (String)} 强转，畸形 JSON 直接 500）。
     */
    public static String strField(Object raw, String name) {
        if (raw == null) return null;
        if (raw instanceof String s) return s;
        throw badRequest("字段 " + name + " 须为字符串");
    }

    /**
     * 解析 {@code YYYY-MM-DD} 日期 — null/空用默认值，无效格式抛 400。
     */
    public static LocalDate dateParam(String raw, LocalDate def, String name) {
        if (raw == null || raw.isBlank()) return def;
        try { return LocalDate.parse(raw.strip()); }
        catch (java.time.format.DateTimeParseException e) {
            throw badRequest(name + " 格式必须为 YYYY-MM-DD: " + raw);
        }
    }

    /** 诊断事件 → SSE 文本帧（允许抛受检异常，调用方按 IO/非 IO 分流）。 */
    @FunctionalInterface
    public interface SseFrame {
        String frame(DiagnosisEvent event) throws Exception;
    }

    /**
     * 断线感知的诊断监听器 — 客户端断开后中止整图，不再烧 LLM。
     *
     * <p>旧实现 {@code catch (Exception ignored)} 把断管与真异常同等吞掉：
     * 客户端走后诊断仍跑满 39 节点烧 LLM。现实现：首次写失败（IO）即记 dead，
     * 后续事件直接抛 {@link ClientDisconnectedException}（ISE，引擎原样透传
     * 中止 eval）；非 IO 异常（序列化等）沿旧行为吞掉保整图。
     * 调用方用 {@link #isClientGone} 判定后静默返回（响应已提交，无需再写）。
     */
    public static DiagnosisEvent.Listener abortingListener(SseEmitter emitter, SseFrame frame) {
        var dead = new AtomicBoolean(false);
        return event -> {
            if (dead.get()) throw new ClientDisconnectedException();
            try {
                emitter.send(frame.frame(event));
            } catch (java.io.IOException e) {
                dead.set(true);
                throw new ClientDisconnectedException(e);
            } catch (Exception ignored) {
                // 非 IO 问题（序列化等）：吞掉保整图，与旧行为一致
            }
        };
    }

    /**
     * 异常链是否由客户端断开引起 — 引擎可能直抛（顺序路径）或包一层上浮
     * （并行分支错误收集），走 cause 链判定，两者都覆盖。
     */
    public static boolean isClientGone(Throwable e) {
        return ClientDisconnectedException.causedBy(e);
    }

    /** 业务校验失败 — 抛 400（统一错误响应，不泄漏内部信息）。 */
    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    /** 资源不存在 — 抛 404。 */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 状态冲突（任务已在运行等）— 抛 409。 */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    /**
     * Handler 统一错误收口 — 异常交给全局 ErrorHandler：业务异常（{@link ApiException}）
     * 原样透传其状态码，其余记日志转 500。handler 内不应手写私有 error() 重复。
     */
    public static void fail(HttpContext ctx, Exception e) {
        if (e instanceof ApiException ae) throw ae;
        LOG.error("HTTP handler error", e);
        throw new ApiException(500, "internal error");
    }
}
