package com.jujin.agent.abilities.backtest;

import com.jujin.agent.quant.backtest.BacktestJobService;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `cancel_backtest` 的**状态区分**：运行中 → 请求取消；已结束 → 无需取消；
 * 不存在 → 明确报找不到。取消只在下一个交易日边界生效，文案必须说清。
 *
 * <p>回测引擎本身的取消语义由 quant 模块测试保证；这里通过反射往服务的 runs 表
 * 注入状态快照，避免真跑一次分钟级回测。
 */
class CancelBacktestTest {

    private static final LocalDate FROM = LocalDate.of(2026, 8, 1);
    private static final LocalDate TO = LocalDate.of(2026, 9, 1);

    private static BacktestJobService service() {
        return new BacktestJobService(List.of(), null, null, null, null);
    }

    private static BacktestAbility ability(BacktestJobService jobs) {
        return new BacktestAbility(List.of(), jobs);
    }

    private static Tool tool(BacktestAbility ability) {
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("cancel_backtest"))
            .findFirst().orElseThrow();
    }

    private static void insertRun(BacktestJobService jobs, String runId, BacktestJobService.State state) {
        try {
            var f = BacktestJobService.class.getDeclaredField("runs");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var runs = (Map<String, BacktestJobService.Run>) f.get(jobs);
            runs.put(runId, new BacktestJobService.Run(runId, state, "momentum", FROM, TO,
                state == BacktestJobService.State.RUNNING ? 30 : 100, "摘要", 1000L, 10, 20,
                "2026-08-15"));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("无法注入回测状态: " + e.getMessage(), e);
        }
    }

    @Test
    void isDeclaredAsWriteTool() {
        var spec = tool(ability(service())).spec();
        assertEquals("cancel_backtest", spec.name());
        assertEquals(Sensitivity.WRITE, spec.sensitivity(), "取消是写操作，需要确认");
        assertNotNull(spec.whenToUse());
        assertTrue(spec.modelDescription().contains("交易日"),
            "说明里要写清停止时机: " + spec.modelDescription());
        assertEquals(List.of("runId"), spec.parametersSchema().get("required"));
    }

    @Test
    void unknownRunIdIsExplicit() throws Exception {
        var r = tool(ability(service())).invoke(Map.of("runId", "bt-nope"));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("找不到回测"), r.text());
    }

    @Test
    void blankRunIdIsRejected() throws Exception {
        var r = tool(ability(service())).invoke(Map.of("runId", "  "));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("缺少 runId"), r.text());
    }

    @Test
    void missingEngineSaysDeploymentIssue() throws Exception {
        var r = tool(ability(null)).invoke(Map.of("runId", "bt-1"));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("回测引擎未就绪"), r.text());
    }

    @Test
    void runningRunRequestsCancelAndExplainsTiming() throws Exception {
        var jobs = service();
        insertRun(jobs, "bt-run", BacktestJobService.State.RUNNING);

        var r = tool(ability(jobs)).invoke(Map.of("runId", "bt-run"));

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("已请求取消"), r.text());
        assertTrue(r.text().contains("下一个交易日边界"), r.text());
        assertTrue(r.text().contains("结果不采用"), r.text());
    }

    @Test
    void endedRunIsNoOpWithState() throws Exception {
        for (var state : List.of(BacktestJobService.State.DONE, BacktestJobService.State.FAILED,
                BacktestJobService.State.CANCELLED)) {
            var jobs = service();
            insertRun(jobs, "bt-ended", state);

            var r = tool(ability(jobs)).invoke(Map.of("runId", "bt-ended"));

            assertEquals(ToolStatus.OK, r.status(), state + " → " + r.text());
            assertTrue(r.text().contains("已结束（" + state + "）"), r.text());
            assertTrue(r.text().contains("无需取消"), r.text());
        }
    }

    /** 注册表里必须能按名字调到（防忘记挂进 toolsFor）。 */
    @Test
    void cancelIsRegistered() {
        var reg = new ToolRegistry().registerAll(ability(service()).toolsFor(AbilityContext.local("CN")));
        assertTrue(reg.has("cancel_backtest"));
        assertTrue(reg.sideEffectingNames().contains("cancel_backtest"));
    }
}
