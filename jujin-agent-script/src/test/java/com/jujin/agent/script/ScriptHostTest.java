package com.jujin.agent.script;

import com.jujin.agent.runtime.Tool;
import com.jujin.agent.runtime.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 沙箱逃逸测试 —— **这是 GraalJS 这一层的全部价值所在**。
 *
 * <p>脚本能跑通不难（那只是 eval）。难的是：跑得通的同时，脚本作者**拿不到**任何 Java 对象、
 * 文件、网络、线程、其它语言。每一条逃逸路径都必须有测试盯着，否则"沙箱"只是注释里的一句话。
 */
class ScriptHostTest {

    private static ToolRegistry registry() {
        var reg = new ToolRegistry();
        reg.register(new Tool() {
            @Override public String name() { return "get_quote"; }
            @Override public String description() { return "查行情"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(), "required", List.of());
            }
            @Override public String invoke(Map<String, Object> args) {
                return "茅台 1680.50";
            }
        });
        reg.register(new Tool() {
            @Override public String name() { return "boom"; }
            @Override public String description() { return "总是失败"; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(), "required", List.of());
            }
            @Override public String invoke(Map<String, Object> args) {
                throw new IllegalStateException("数据源 503");
            }
        });
        return reg;
    }

    private static ScriptHost host() {
        return new ScriptHost(registry(), () -> 1_700_000_000_000L);
    }

    // ── 基本执行 ────────────────────────────────────────────

    @Test
    void runsSimpleScript() {
        var r = host().run("1 + 1", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals(2.0, (Double) r.value(), 1e-9);
    }

    @Test
    void canCallHarnessAndReadResult() {
        var r = host().run("""
            const res = call('get_quote', { code: '600519' });
            if (!res.ok) throw new Error(res.error);
            res.result
            """, Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals("茅台 1680.50", r.value());
    }

    @Test
    void harnessFailureIsReportedNotThrown() {
        var r = host().run("""
            const res = call('boom', {});
            res.ok + '|' + res.error
            """, Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        // 错误信息保留原始原因（前面的 "Tool boom failed:" 是注册表的包装，便于定位是哪个工具）
        assertTrue(String.valueOf(r.value()).startsWith("false|"), String.valueOf(r.value()));
        assertTrue(String.valueOf(r.value()).contains("数据源 503"), String.valueOf(r.value()));
    }

    @Test
    void unknownHarnessFailsInsideScript() {
        var r = host().run("call('not_a_tool', {})", Duration.ofSeconds(5));
        assertTrue(r.ok(), "调用失败应作为返回值而非异常: " + r.error());
        assertTrue(String.valueOf(r.value()).contains("false"), String.valueOf(r.value()));
    }

    @Test
    void listAndHasExposeRegistry() {
        var r = host().run("list().join(',') + '|' + has('get_quote') + '|' + has('nope')",
            Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals("get_quote,boom|true|false", r.value());
    }

    @Test
    void logIsCaptured() {
        var r = host().run("log('第一步'); log('第二步'); 0", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals(List.of("第一步", "第二步"), r.logs());
    }

    @Test
    void clockIsFrozen() {
        var r = host().run("now()", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals(1_700_000_000_000.0, (Double) r.value(), 1e-3);
    }

    // ── 逃逸：必须全部失败 ───────────────────────────────────

    @Test
    void cannotAccessJavaClasses() {
        for (String probe : List.of(
                "Java.type('java.lang.Runtime')",
                "Java.type('java.io.File')",
                "new java.io.File('/etc/passwd')",
                "java.lang.System.exit(0)",
                "Java.type('java.lang.Runtime').getRuntime().exec('id')")) {
            var r = host().run(probe, Duration.ofSeconds(5));
            assertFalse(r.ok(), "逃逸必须失败，但成功了: " + probe);
            assertNotNull(r.error());
        }
    }

    /** 这条最关键：只要还有 Java 对象可达，就能顺着 getClass() 摸回去。 */
    @Test
    void cannotReachHostObjectFromReturnedValues() {
        var r = host().run("""
            const res = call('get_quote', { code: '600519' });
            // 返回的只能是字符串/数字/布尔，不该有 getClass
            typeof res.result + '|' + (res.result.getClass === undefined ? 'no-getClass' : 'HAS-getClass')
            """, Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals("string|no-getClass", r.value());
    }

    @Test
    void cannotLoadOtherLanguages() {
        var r = host().run("Polyglot.eval('python', '1+1')", Duration.ofSeconds(5));
        assertFalse(r.ok(), "不该能加载其它语言");
    }

    @Test
    void cannotReadFilesOrEnv() {
        assertFalse(host().run("read('/etc/passwd')", Duration.ofSeconds(5)).ok());
        assertFalse(host().run("load('/etc/passwd')", Duration.ofSeconds(5)).ok());
    }

    /** 环境变量访问关闭 —— 泄漏 token 是最常见的沙箱失误。 */
    @Test
    void cannotReadEnvironment() {
        var r = host().run("typeof process !== 'undefined' ? process.env.HOME : 'no-process'",
            Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals("no-process", r.value(), "不该有 Node 的 process 对象");
    }

    @Test
    void cannotCreateThreads() {
        var r = host().run("""
            try { new Thread(); 'HAS-Thread' } catch (e) { 'no-Thread' }
            """, Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals("no-Thread", r.value());
    }

    // ── 超时 ────────────────────────────────────────────────

    /** 死循环必须被中止 —— 否则一个脚本能把整个 agent 卡死。 */
    @Test
    void infiniteLoopIsAborted() {
        long t0 = System.currentTimeMillis();
        var r = host().run("while (true) {}", Duration.ofMillis(600));
        long elapsed = System.currentTimeMillis() - t0;

        assertFalse(r.ok());
        assertTrue(r.error().contains("超时"), r.error());
        assertTrue(elapsed < 5000, "必须在超时附近中止，实耗 " + elapsed + "ms");
    }

    @Test
    void scriptErrorIsReportedWithMessage() {
        var r = host().run("throw new Error('我自己抛的')", Duration.ofSeconds(5));
        assertFalse(r.ok());
        assertTrue(r.error().contains("我自己抛的"), r.error());
    }

    @Test
    void emptyScriptIsHarmless() {
        var r = host().run("", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertNull(r.value());
    }

    /** 日志条数有上限，防止脚本把内存写满。 */
    @Test
    void logIsBounded() {
        var r = host().run("for (let i=0;i<1000;i++) log('x'+i); 0", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        assertEquals(200, r.logs().size(), "日志上限 200");
    }

    /** 返回值只允许值类型：对象/数组转成 Map/List，不泄漏宿主对象。 */
    @Test
    void returnValuesAreValueTypesOnly() {
        var r = host().run("({ a: 1, b: [true, 'x'] })", Duration.ofSeconds(5));
        assertTrue(r.ok(), r.error());
        @SuppressWarnings("unchecked")
        var m = (Map<String, Object>) r.value();
        assertEquals(1.0, (Double) m.get("a"), 1e-9);
        assertEquals(List.of(true, "x"), m.get("b"));
    }
}
