package com.jujin.agent.abilities.backtest;

import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `run_backtest` 的**参数纪律** —— 引擎由 quant 的 166 个测试保证；
 * 这里只钉"工具层不该把错误输入送进引擎"。
 *
 * <p>参数错了必须在**装配之前**被拒 —— 否则用户要等几分钟才看到"策略名拼错了"。
 */
class RunBacktestTest {

    /** 用**真实插件**：手写 StrategyPlugin 假实现要覆盖的方法太多，且会随接口漂移。 */
    private static StrategyPlugin momentum() {
        return new com.jujin.agent.quant.strategy.MomentumPlugin();
    }

    private static Tool tool() {
        var a = new BacktestAbility(List.of(momentum()));
        return a.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("run_backtest")).findFirst().orElseThrow();
    }

    @Test
    void exposesRunBacktestAsReadTool() {
        var spec = tool().spec();
        assertEquals("run_backtest", spec.name());
        assertEquals(Sensitivity.READ, spec.sensitivity(), "回测只读历史数据，不改状态");
        assertNotNull(spec.whenToUse());
    }

    @Test
    void unknownStrategyFailsFastWithList() throws Exception {
        String out = tool().invoke(Map.of("strategy", "nope", "from", "2024-01-01", "to", "2024-06-01")).text();
        assertTrue(out.contains("未知策略"), out);
        assertTrue(out.contains("momentum"), "要列出可用策略: " + out);
    }

    @Test
    void badDateFormatIsExplicit() throws Exception {
        String out = tool().invoke(Map.of("strategy", "momentum", "from", "2024/01/01", "to", "2024-06-01")).text();
        assertTrue(out.contains("YYYY-MM-DD"), out);
    }

    @Test
    void reversedRangeIsRejected() throws Exception {
        String out = tool().invoke(Map.of("strategy", "momentum", "from", "2024-06-01", "to", "2024-01-01")).text();
        assertTrue(out.contains("截止日必须晚于起始日"), out);
    }

    @Test
    void overLongRangeIsRejected() throws Exception {
        String out = tool().invoke(Map.of("strategy", "momentum", "from", "2000-01-01", "to", "2024-01-01")).text();
        assertTrue(out.contains("区间过长"), out);
    }

    @Test
    void nonPositiveCapitalIsRejected() throws Exception {
        String out = tool().invoke(Map.of("strategy", "momentum",
            "from", "2024-01-01", "to", "2024-06-01", "capital", -5)).text();
        assertTrue(out.contains("初始资金必须为正数"), out);
    }

    @Test
    void missingEngineSaysDeploymentIssue() throws Exception {
        String out = tool().invoke(Map.of("strategy", "momentum", "from", "2024-01-01", "to", "2024-06-01")).text();
        assertTrue(out.contains("回测引擎未就绪"), out);
    }

    /** 历史别名已退场：trend 必须按未知策略拒绝，不能静默映射到 momentum。 */
    @Test
    void legacyStrategyAliasIsRejected() throws Exception {
        String out = tool().invoke(Map.of("strategy", "trend", "from", "2024-01-01", "to", "2024-06-01")).text();
        assertTrue(out.contains("未知策略"), out);
        assertTrue(out.contains("momentum"), "拒绝信息应列出 canonical 可选值: " + out);
    }

    /** 提交形态：run_backtest 与 get_backtest_result 成对出现。 */
    @Test
    void exposesResultQueryTool() {
        var a = new BacktestAbility(List.of(momentum()));
        var names = a.toolsFor(AbilityContext.local("CN")).stream().map(Tool::name).toList();
        assertTrue(names.contains("run_backtest"));
        assertTrue(names.contains("get_backtest_result"), "提交后必须能查: " + names);
    }

    /** 无效 runId 要明说句柄失效，而不是空结果。 */
    /** 0 笔成交必须顶部告警 —— 否则"0 收益 0 回撤"读起来像"策略很稳"。 */
    @Test
    void zeroTradesIsFlagged() throws Exception {
        var m = java.lang.reflect.Method.class; // 保持编译期无依赖，仅用反射校验方法存在
        var fmt = BacktestAbility.class.getDeclaredMethod("formatResult",
            com.jujin.agent.quant.contract.StrategyPlugin.class,
            com.jujin.agent.quant.backtest.BacktestResult.class, long.class, int.class);
        fmt.setAccessible(true);

        var metrics = new com.jujin.agent.quant.backtest.BacktestMetrics(
            0, 0, -0.1245, -0.025, 0, 0, 0, 0, 0, 0, 0, 0, 0, 64, 0);
        var cfg = new com.jujin.agent.quant.backtest.BacktestConfig(
            java.time.LocalDate.of(2024, 6, 3), java.time.LocalDate.of(2024, 8, 30),
            100_000, 0.001, 0.0003, 0.0005, "399006", 5, 0.00001, Map.of());
        var result = new com.jujin.agent.quant.backtest.BacktestResult(
            cfg, "momentum", List.of(), metrics);

        String out = (String) fmt.invoke(null, momentum(), result, 108_000L, 64);

        assertTrue(out.contains("0 笔成交"), out);
        assertTrue(out.contains("不具统计意义"), out);
        assertTrue(out.contains("简单超额"), "要给出组合−基准口径: " + out);
        assertTrue(out.contains("Jensen α"), "要标明 alpha 是 β 调整: " + out);
    }

    @Test
    void unknownRunIdIsExplicit() throws Exception {
        var a = new BacktestAbility(List.of(momentum()));
        var get = a.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_backtest_result")).findFirst().orElseThrow();
        String out = get.invoke(Map.of("runId", "bt-999")).text();
        assertTrue(out.contains("找不到回测"), out);
    }
}
