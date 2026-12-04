package com.jujin.agent.abilities.backtest;

import com.jujin.agent.abilities.diagnosis.DiagnosisRunService;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.db.FileRunStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 统一长任务工具：同一组 get_task_status/result/cancel_task 覆盖回测与 full 深挖。 */
class TaskToolsTest {

    private static DiagnosisPort port() {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String a, String c, Market m, String s,
                                                   com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return null;
            }
            @Override public DiagnosisResult full(String a, String c, Market m, String s,
                                                  com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return null;
            }
        };
    }

    private static BacktestAbility ability(Path home, DiagnosisRunService service, FileRunStore store) {
        return new BacktestAbility(List.of(), null, null, null, service, store);
    }

    private static Tool tool(BacktestAbility ability, String name) {
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void diagnosisStatusAndResultRouteThroughUnifiedTools(@TempDir Path home) throws Exception {
        var store = new FileRunStore(home, Clock.systemUTC());
        var service = new DiagnosisRunService(port(), store, new RunCancellations());
        var id = store.create(DiagnosisRunService.KIND, "local", "深挖 600519").id();
        store.markRunning(id);
        store.finish(id, RunStatus.SUCCEEDED, "结论：BUY", null);

        var status = tool(ability(home, service, store), "get_task_status")
            .invoke(Map.of("runId", id.value()));
        assertEquals(ToolStatus.OK, status.status(), status.text());
        assertTrue(status.text().contains("已完成"), status.text());
        assertTrue(status.text().contains("结论：BUY"), status.text());

        var result = tool(ability(home, service, store), "get_task_result")
            .invoke(Map.of("runId", id.value()));
        assertEquals(ToolStatus.OK, result.status(), result.text());
        assertTrue(result.text().contains("结论：BUY"), result.text());
    }

    @Test
    void diagnosisCancelUsesUnifiedTool(@TempDir Path home) throws Exception {
        var store = new FileRunStore(home, Clock.systemUTC());
        var service = new DiagnosisRunService(port(), store, new RunCancellations());
        var id = store.create(DiagnosisRunService.KIND, "local", "深挖 600519").id();

        var out = tool(ability(home, service, store), "cancel_task")
            .invoke(Map.of("runId", id.value()));
        assertEquals(ToolStatus.OK, out.status(), out.text());
        assertTrue(out.text().contains("结果不再采用"), out.text());
        assertEquals(RunStatus.CANCELLED, store.get(id).orElseThrow().status());
    }

    @Test
    void unknownAndMalformedIdsAreExplicit(@TempDir Path home) throws Exception {
        var store = new FileRunStore(home, Clock.systemUTC());
        var service = new DiagnosisRunService(port(), store, new RunCancellations());
        var ability = ability(home, service, store);

        assertEquals(ToolStatus.FAILED,
            tool(ability, "get_task_status").invoke(Map.of()).status());
        assertEquals(ToolStatus.FAILED,
            tool(ability, "get_task_status").invoke(Map.of("runId", "../x")).status());
        assertEquals(ToolStatus.FAILED,
            tool(ability, "get_task_result").invoke(Map.of("runId", "r-nope")).status());
        assertEquals(ToolStatus.FAILED,
            tool(ability, "cancel_task").invoke(Map.of("runId", "r-nope")).status());
    }
}
