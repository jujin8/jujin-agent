package com.jujin.agent.local.ability;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 数据回填工具：状态只读，启停必须按 WRITE 走审批，且不假装成功。 */
class DataBackfillAbilityTest {

    /** 可控的测试替身；生产由 DataBackfillService 适配。 */
    private static final class FakeControl implements DataBackfillAbility.BackfillControl {
        Map<String, Object> status = status("idle", 0, false);
        Set<String> startedPhases;
        List<String> startedCodes;
        LocalDate startedSince;
        boolean startedRestart;
        int stops;
        RuntimeException startError;

        @Override public Map<String, Object> status() { return status; }

        @Override public Map<String, Object> start(Set<String> phases, List<String> codes,
                                                   LocalDate since, boolean restart) {
            if (startError != null) throw startError;
            startedPhases = phases;
            startedCodes = codes;
            startedSince = since;
            startedRestart = restart;
            status = status("running", 5, true);
            return status;
        }

        @Override public void stop() { stops++; }

        static Map<String, Object> status(String state, int percent, boolean running) {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", state);
            m.put("percent", percent);
            m.put("running", running);
            m.put("updatedAt", "2026-12-08T10:30:00Z");
            m.put("klineWindows", List.of(Map.of(
                "start", "2024-12-09", "end", "2026-12-08", "status", "running")));
            m.put("phases", Map.of("kline_daily", Map.of(
                "status", "running", "completed", percent, "total", 100)));
            return m;
        }
    }

    private static Tool tool(DataBackfillAbility ability, String name) {
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void statusIsReadOnlyAndShowsProgress() throws Exception {
        var control = new FakeControl();
        control.status = FakeControl.status("running", 42, true);
        var result = tool(new DataBackfillAbility(control), "get_data_backfill").invoke(Map.of());

        assertEquals(ToolStatus.OK, result.status());
        assertTrue(result.text().contains("运行中"), result.text());
        assertTrue(result.text().contains("42%"), result.text());
        assertTrue(result.text().contains("2024-12-09 → 2026-12-08"), result.text());
        assertTrue(result.text().contains("kline_daily 42/100"), result.text());
    }

    @Test
    void startUsesDefaultsAndReportsAccepted() throws Exception {
        var control = new FakeControl();
        var result = tool(new DataBackfillAbility(control), "control_data_backfill")
            .invoke(Map.of("action", "start"));

        assertEquals(ToolStatus.OK, result.status());
        assertEquals(Set.of("kline_daily", "periods", "adjfactor"), control.startedPhases);
        assertEquals(List.of(), control.startedCodes);
        assertNull(control.startedSince);
        assertFalse(control.startedRestart);
        assertTrue(result.text().contains("已启动"), result.text());
    }

    @Test
    void startWhileRunningDoesNotDuplicate() throws Exception {
        var control = new FakeControl();
        control.status = FakeControl.status("running", 10, true);
        var result = tool(new DataBackfillAbility(control), "control_data_backfill")
            .invoke(Map.of("action", "start"));

        assertEquals(ToolStatus.OK, result.status());
        assertNull(control.startedPhases, "已在运行时不得再次启动");
        assertTrue(result.text().contains("已在运行"), result.text());
    }

    @Test
    void stopRequestsCancel() throws Exception {
        var control = new FakeControl();
        control.status = FakeControl.status("running", 10, true);
        var result = tool(new DataBackfillAbility(control), "control_data_backfill")
            .invoke(Map.of("action", "stop"));

        assertEquals(ToolStatus.OK, result.status());
        assertEquals(1, control.stops);
        assertTrue(result.text().contains("已请求暂停"), result.text());
    }

    @Test
    void invalidActionOrDateFails() throws Exception {
        var control = new FakeControl();
        var ability = new DataBackfillAbility(control);
        var badAction = tool(ability, "control_data_backfill").invoke(Map.of("action", "pause"));
        var badDate = tool(ability, "control_data_backfill")
            .invoke(Map.of("action", "start", "since", "2026/12/08"));

        assertEquals(ToolStatus.FAILED, badAction.status());
        assertEquals(ToolStatus.FAILED, badDate.status());
        assertTrue(badDate.text().contains("YYYY-MM-DD"), badDate.text());
    }

    @Test
    void startFailureIsNotReportedAsSuccess() throws Exception {
        var control = new FakeControl();
        control.startError = new IllegalStateException("正在运行中");
        var result = tool(new DataBackfillAbility(control), "control_data_backfill")
            .invoke(Map.of("action", "start"));

        assertEquals(ToolStatus.FAILED, result.status());
        assertTrue(result.text().contains("正在运行中"), result.text());
    }

    @Test
    void toolSensitivitySeparatesReadAndWrite() {
        var ability = new DataBackfillAbility(new FakeControl());
        assertEquals(com.jujin.agent.runtime.core.Sensitivity.READ,
            tool(ability, "get_data_backfill").sensitivity());
        assertEquals(com.jujin.agent.runtime.core.Sensitivity.WRITE,
            tool(ability, "control_data_backfill").sensitivity());
    }
}
