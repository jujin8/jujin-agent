package com.jujin.agent.harness.script;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.Market;
import com.jujin.agent.runtime.Tool;
import com.jujin.agent.runtime.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `run_script` 的编排能力 —— 这是"改在搭接上"的验收点。
 *
 * <p>要证明的是：**不用改 Java，就能组合出新的分析流程**。所以用例都写成"真实会写的脚本"，
 * 而不是语法测试。
 */
class ScriptToolTest {

    private static Tool fixed(String name, String answer) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of("code", Map.of("type", "string")),
                    "required", List.of());
            }
            @Override public String invoke(Map<String, Object> args) {
                return answer.replace("{code}", String.valueOf(args.get("code")));
            }
        };
    }

    /** 装好能力 + run_script 的注册表。 */
    private static ToolRegistry registry(Tool... caps) {
        var reg = new ToolRegistry();
        for (var t : caps) reg.register(t);
        var market = Market.CN;
        new ScriptTool().registerInto(reg, AccountContext.local(), market);
        return reg;
    }

    @Test
    void registersRunScript() {
        var reg = registry(fixed("get_quote", "q"));
        assertTrue(reg.has("run_script"));
    }

    /** 核心用例：多只票 → 过滤 → 汇总，一次往返完成。 */
    @Test
    void canComposeMultipleToolsInOneCall() {
        var reg = registry(fixed("get_quote", "价格{code}"));

        String out = reg.invoke("run_script", Map.of("code", """
            const codes = ['600519', '000858', '601318'];
            const rows = codes.map(c => call('get_quote', { code: c }).result);
            rows.filter(r => r.includes('价格')).join(' / ')
            """));

        assertTrue(out.contains("脚本完成"), out);
        assertTrue(out.contains("价格600519"), out);
        assertTrue(out.contains("价格601318"), out);
    }

    /** 脚本里能拿到工具清单，避免模型瞎猜名字。 */
    @Test
    void canIntrospectAvailableTools() {
        var reg = registry(fixed("get_quote", "q"), fixed("search_news", "n"));
        String out = reg.invoke("run_script", Map.of("code", "list().join(',')"));
        assertTrue(out.contains("get_quote"), out);
        assertTrue(out.contains("search_news"), out);
    }

    /** 条件分叉：这才是"脚本"相对"逐次调工具"的价值 —— 中间值不需要往返。 */
    @Test
    void canBranchOnIntermediateValues() {
        var reg = registry(fixed("deep_diagnosis", "BUY"));
        String out = reg.invoke("run_script", Map.of("code", """
            const d = call('deep_diagnosis', { codes: '600519' }).result;
            d === 'BUY' ? '该加仓' : '该观察'
            """));
        assertTrue(out.contains("该加仓"), out);
    }

    /** 工具失败可被脚本捕获并降级处理 —— 不是整段脚本崩掉。 */
    @Test
    void scriptCanHandleToolFailure() {
        var reg = registry(new Tool() {
            @Override public String name() { return "flaky"; }
            @Override public String description() { return "flaky"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public String invoke(Map<String, Object> args) {
                throw new IllegalStateException("数据源 503");
            }
        });
        String out = reg.invoke("run_script", Map.of("code", """
            const r = call('flaky', {});
            r.ok ? 'ok' : ('降级：' + r.error)
            """));
        assertTrue(out.contains("降级"), out);
        assertTrue(out.contains("503"), out);
    }

    /** run_script 自己不出现在脚本能力里（防递归）。 */
    @Test
    void runScriptIsNotVisibleInsideScript() {
        var reg = registry(fixed("get_quote", "q"));
        String out = reg.invoke("run_script", Map.of("code", "has('run_script') ? '可见' : '不可见'"));
        assertTrue(out.contains("不可见"), out);
    }

    /** 沙箱在工具层同样是封死的（不只 ScriptHost 单测）。 */
    @Test
    void sandboxHoldsThroughTheTool() {
        var reg = registry(fixed("get_quote", "q"));
        String out = reg.invoke("run_script", Map.of("code", "Java.type('java.lang.Runtime')"));
        assertTrue(out.contains("脚本执行失败") || out.contains("失败"), out);
    }

    /** 超时在工具层生效。 */
    @Test
    void timeoutThroughTheTool() {
        var reg = registry(fixed("get_quote", "q"));
        long t0 = System.currentTimeMillis();
        String out = reg.invoke("run_script", Map.of("code", "while(true){}", "timeoutSec", 1));
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(out.contains("超时"), out);
        assertTrue(elapsed < 8000, "应在超时附近中止，实耗 " + elapsed + "ms");
    }

    @Test
    void emptyScriptIsExplicit() {
        var reg = registry(fixed("get_quote", "q"));
        assertTrue(reg.invoke("run_script", Map.of("code", "  ")).contains("为空"));
    }

    /** 无返回值时提示"最后一行要是表达式"—— 这是最常见的写法错。 */
    @Test
    void missingReturnValueIsHinted() {
        var reg = registry(fixed("get_quote", "q"));
        String out = reg.invoke("run_script", Map.of("code", "const x = 1;"));
        assertTrue(out.contains("无返回值"), out);
        assertTrue(out.contains("最后一行"), out);
    }
}
