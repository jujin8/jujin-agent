package com.jujin.agent.http.support;

import com.jujin.agent.assess.core.ClientDisconnectedException;
import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.sse.SseEmitter;

import java.time.LocalDate;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 统一 HTTP handler 辅助 — 参数解析与错误响应。
 *
 * <p>原散落在 {@code DataUtils}（数据模块）与各 handler 中的 HTTP 参数解析
 * 收敛于此，数据模块不再依赖 freeway-http。业务校验失败用 {@link ApiException}
 * 抛出，由全局 ErrorMapper 统一映射，不在 handler 内手写错误体。
 *
 * <p><b>handler 不接异常</b>：ErrorMapper 已经把 ApiException 映射成对应状态码、
 * 把其余异常记日志转 500，所以 {@code handle()} 里不需要 try/catch ——
 * 那些外壳只会重复一次同样的判断。
 */
public final class ApiSupport {

    private ApiSupport() {}

    /** Read a path variable as a nullable string. */
    public static String pathVar(HttpExchange ctx, String name) {
        return ctx.pathVar(name).orElse(null);
    }

    /** Read a query parameter as a nullable string. */
    public static String queryParam(HttpExchange ctx, String name) {
        return ctx.queryParam(name).orElse(null);
    }

    /** Read a query parameter with a default value. */
    public static String queryParam(HttpExchange ctx, String name, String def) {
        return ctx.queryParam(name).filter(v -> !v.isBlank()).orElse(def);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpExchange ctx, String name, int def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    /** Parse double query parameter with default. */
    public static double dblParam(HttpExchange ctx, String name, double def) {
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

    /**
     * 投资风格参数收口：空值用默认 value；非 canonical id（含历史别名）直接 400。
     * 不在这里静默回退，否则 trend 这类历史别名或拼错会看起来"跑成功了"，实际换了策略。
     */
    public static String investStyleParam(String raw) {
        if (raw == null || raw.isBlank()) return "value";
        String normalized = raw.toLowerCase().strip();
        if (!InvestStyle.isCanonical(normalized)) {
            throw badRequest("未知投资风格: " + raw + "（可选: "
                + String.join(", ", InvestStyle.ALL.stream().map(InvestStyle::id).toList()) + "）");
        }
        return normalized;
    }

    /** 资源不存在 — 抛 404。 */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 状态冲突（任务已在运行等）— 抛 409。 */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    // 这里曾有 fail(ctx, e)：业务异常原样抛回、其余记日志转 500。
    // 它与 AppModule 里的全局 ErrorMapper（ApiException → 各自状态码，
    // 其余 LOG.error + 500）做的**是同一件事**，于是 32 个 handler 各自包了一层
    // try/catch 去调它 —— 而异常本来就会一路抛到 ErrorMapper。
    // handler 不再接异常后，这个方法没有调用点，随最后一批外壳一起删除
    // （check-retired.sh 盯着它别被写回来）。
}
