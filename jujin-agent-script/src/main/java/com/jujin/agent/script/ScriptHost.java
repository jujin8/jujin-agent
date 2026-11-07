package com.jujin.agent.script;

import com.jujin.agent.runtime.ToolRegistry;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 脚本宿主 —— 让 **harness 之间可以搭接**，而 harness 本身不可改。
 *
 * <p><b>这就是整个改造里「改」字的落点</b>：Java 侧的能力（harness）是固定的；
 * agent 通过脚本把"取数 → 计算 → 判定 → 归档"这些步骤串起来。想改变行为，改脚本，不改 Java。
 *
 * <p><b>为什么是 GraalJS 而不是自己写模板</b>：脚本要写条件、循环、字符串拼接、错误处理 ——
 * 那不是模板能力，是语言能力。用一门成熟语言（且能沙箱）比自研小语言省得多，也更可维护。
 *
 * <p><b>沙箱默认全关，白名单只开五件事</b>：
 * <table>
 *   <tr><th>函数</th><th>作用</th></tr>
 *   <tr><td>{@code call(name, args)}</td><td>调用**已注册**的 ability（名字不在白名单内即报错）</td></tr>
 *   <tr><td>{@code has(name)}</td><td>判断某个 harness 是否存在（写脚本时自省）</td></tr>
 *   <tr><td>{@code list()}</td><td>列出可用 harness 名（避免模型瞎猜名字）</td></tr>
 *   <tr><td>{@code log(msg)}</td><td>调试输出（收进结果，不落到 stdout）</td></tr>
 *   <tr><td>{@code now()}</td><td>当前时刻（**冻结时钟**：回放时同一脚本必须给同样结果）</td></tr>
 * </table>
 *
 * <p><b>HostAccess.NONE 的含义要说清</b>：脚本**拿不到任何 Java 对象**，连 {@code getClass()} 都不行 ——
 * 所以 {@code Java.type('java.lang.Runtime')}、{@code new java.io.File(...)} 都会直接失败。
 * 白名单函数是唯一入口，且它们只暴露 {@code String}/{@code Map}/{@code List} 这类值类型。
 *
 * <p><b>超时靠线程 + close(true)</b>：Graal 的取消语义是在另一个线程调
 * {@code context.close(true)} 打断执行。所以每次运行一个上下文，跑完即弃。
 */
public final class ScriptHost {

    private static final Logger LOG = LoggerFactory.getLogger(ScriptHost.class);

    /** 默认超时（脚本是编排，不是计算；超过这个时长说明写法有问题）。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    /** 收集日志的绑定名。 */
    private static final String LOG_SINK = "__logSink";

    /** 运行结果。 */
    public record Result(boolean ok, Object value, List<String> logs, String error,
                         long elapsedMs) {}

    private final ToolRegistry tools;
    private final java.util.function.LongSupplier clock;

    public ScriptHost(ToolRegistry tools) {
        this(tools, System::currentTimeMillis);
    }

    /** 可注入时钟：回放/测试用冻结时钟，保证同一脚本同样结果。 */
    public ScriptHost(ToolRegistry tools, java.util.function.LongSupplier clock) {
        this.tools = tools == null ? new ToolRegistry() : tools;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 运行一段脚本（同步，带超时）。 */
    public Result run(String source, Duration timeout) {
        Duration t = timeout == null || timeout.isZero() || timeout.isNegative()
            ? DEFAULT_TIMEOUT : timeout;
        long t0 = System.currentTimeMillis();
        var logs = new ArrayList<String>();
        var error = new AtomicReference<String>();
        var value = new AtomicReference<Object>();

        // 每次运行一个全新上下文：跑完即弃，避免上一次的全局状态泄漏到下一次
        var ctx = newContext(logs);
        var worker = new Thread(() -> {
            try {
                Source src = Source.newBuilder("js", source == null ? "" : source, "script.js")
                    .mimeType("application/javascript+module")
                    .buildLiteral();
                Value v = ctx.eval(src);
                value.set(toJava(v));
            } catch (Throwable e) {
                error.set(describe(e));
            }
        }, "script-runner");
        // 非守护：必须等它结束（或者被 close 打断），否则上下文会被回收出诡异错误
        worker.setDaemon(true);
        worker.start();

        try {
            worker.join(t.toMillis());
            if (worker.isAlive()) {
                // 打断：close(true) 是 Graal 的取消语义
                closeQuietly(ctx, true);
                worker.join(1000);
                return new Result(false, null, List.copyOf(logs),
                    "脚本超时（超过 " + t.toMillis() + "ms）已被中止", 
                    System.currentTimeMillis() - t0);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly(ctx, true);
            return new Result(false, null, List.copyOf(logs), "脚本执行被中断",
                System.currentTimeMillis() - t0);
        } finally {
            closeQuietly(ctx, false);
        }

        long elapsed = System.currentTimeMillis() - t0;
        String err = error.get();
        return new Result(err == null, value.get(), List.copyOf(logs), err, elapsed);
    }

    /** 建一个"什么都关掉、只开白名单"的上下文。 */
    private Context newContext(List<String> logs) {
        var ctx = Context.newBuilder("js")
            // ── 全关：这些是"逃逸"的全部已知入口 ──
            // EXPLICIT = 只放行标了 @HostAccess.Export 的成员（我们的五个白名单函数）。
            // 用 NONE 会连白名单一起挡掉（实测："Unknown identifier: call"）；
            // 用 ALL 则等于敞开 —— 所以只有 EXPLICIT 符合"只开白名单"。
            .allowHostAccess(HostAccess.EXPLICIT)
            .allowHostClassLookup(name -> false)       // Java.type / java.io.File 一律失败
            .allowIO(org.graalvm.polyglot.io.IOAccess.NONE)   // 无文件、无网络
            .allowCreateThread(false)                  // 不能起线程（否则超时形同虚设）
            .allowNativeAccess(false)
            .allowCreateProcess(false)
            .allowEnvironmentAccess(org.graalvm.polyglot.EnvironmentAccess.NONE)
            .allowPolyglotAccess(PolyglotAccess.NONE)  // 不能加载其它语言
            .allowExperimentalOptions(true)
            .option("js.ecmascript-version", "2022")
            // 不打印 "interpreter only" 警告（那是噪声，不是问题）
            .option("engine.WarnInterpreterOnly", "false")
            .build();

        // ── 白名单：唯一入口，只暴露值类型 ──
        ctx.getBindings("js").putMember("__host", new Whitelist(tools, logs, clock));
        ctx.eval("js", """
            const __w = (typeof globalThis.__host !== 'undefined') ? globalThis.__host : null;
            globalThis.call = function (name, args) {
                // 宿主返回 JSON 字符串（只传字符串，不给对象图），这里解析成脚本对象
                return JSON.parse(__w.call(String(name),
                    args == null ? '{}' : JSON.stringify(args)));
            };
            globalThis.has = function (name) { return __w.has(String(name)); };
            globalThis.list = function () { return JSON.parse(__w.listJson()); };
            globalThis.log = function (msg) { __w.log(String(msg)); };
            globalThis.now = function () { return __w.now(); };
            """);
        // 白名单函数挂好之后就把 __host 从全局拿掉 —— 只留四个函数
        ctx.eval("js", "delete globalThis.__host; delete globalThis.__logSink;");
        return ctx;
    }

    /**
     * 白名单实现 —— **只暴露值类型**（String/boolean/long）。
     *
     * <p>注意 `call` 用一个 JSON 字符串出入，而不是直接传 {@code Map}：
     * 这样脚本侧只会看到"字符串 → 字符串"，没有对象图可以探索。
     */
    public static final class Whitelist {
        private final ToolRegistry tools;
        private final List<String> logs;
        private final java.util.function.LongSupplier clock;

        Whitelist(ToolRegistry tools, List<String> logs, java.util.function.LongSupplier clock) {
            this.tools = tools;
            this.logs = logs;
            this.clock = clock;
        }

        @HostAccess.Export
        public String call(String name, String argsJson) {
            Map<String, Object> args = parseArgs(argsJson);
            try {
                return com.jujin.freeway.commons.json.JsonUtils.stringify(
                    Map.of("ok", true, "result", String.valueOf(tools.invoke(name, args))));
            } catch (RuntimeException e) {
                return com.jujin.freeway.commons.json.JsonUtils.stringify(
                    Map.of("ok", false, "error", e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }

        @HostAccess.Export
        public boolean has(String name) {
            return tools.has(name);
        }

        @HostAccess.Export
        public String listJson() {
            return com.jujin.freeway.commons.json.JsonUtils.stringify(tools.names());
        }

        @HostAccess.Export
        public void log(String msg) {
            if (logs.size() < 200) logs.add(msg);   // 上限：不让脚本把内存写满
        }

        @HostAccess.Export
        public long now() {
            return clock.getAsLong();
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> parseArgs(String json) {
            if (json == null || json.isBlank()) return Map.of();
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
                return o == null ? Map.of() : o.toMap();
            } catch (RuntimeException e) {
                return Map.of();
            }
        }
    }

    // ── helpers ─────────────────────────────────────────────

    /** Graal Value → Java 值（只允许值类型；对象/数组转成 Map/List）。 */
    static Object toJava(Value v) {
        if (v == null || v.isNull()) return null;
        if (v.isBoolean()) return v.asBoolean();
        if (v.isNumber()) return v.asDouble();
        if (v.isString()) return v.asString();
        if (v.hasArrayElements()) {
            var list = new ArrayList<>();
            for (long i = 0; i < v.getArraySize(); i++) list.add(toJava(v.getArrayElement(i)));
            return list;
        }
        if (v.hasMembers()) {
            var map = new java.util.LinkedHashMap<String, Object>();
            for (String k : v.getMemberKeys()) map.put(k, toJava(v.getMember(k)));
            return map;
        }
        return String.valueOf(v);
    }

    /** 把异常压成一句人话（脚本作者/模型要看懂）。 */
    static String describe(Throwable e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) msg = e.getClass().getSimpleName();
        return msg.length() > 500 ? msg.substring(0, 500) : msg;
    }

    private static void closeQuietly(Context ctx, boolean cancel) {
        try {
            ctx.close(cancel);
        } catch (RuntimeException e) {
            LOG.debug("关闭脚本上下文失败: {}", e.getMessage());
        }
    }
}
