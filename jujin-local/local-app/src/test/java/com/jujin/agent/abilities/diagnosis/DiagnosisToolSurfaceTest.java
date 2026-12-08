package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.run.DiagnosisRunService;

import com.jujin.agent.abilities.backtest.BacktestAbility;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.AccountContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工具面切换后的两条契约：**full 提交即返回**、**七种状态措辞可区分**。
 *
 * <p>用真的 `FileRunStore` 与假的 DAG 端口：要验的是工具说什么，不是图跑得对不对。
 */
class DiagnosisToolSurfaceTest {

    // ── full 不再等结果 ─────────────────────────────────────

    @Test
    void fullSubmitsRunAndReturnsImmediately(@TempDir Path home) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var service = new DiagnosisRunService(blockingPort(started, release), store, new com.jujin.agent.runtime.run.RunCancellations());
        var ability = new DiagnosisAbility(blockingPort(started, release), null, service);
        var tool = tool(ability, "deep_diagnosis");

        long t0 = System.currentTimeMillis();
        String out = tool.invoke(Map.of("codes", "600519", "depth", "full")).text();
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(out.contains("已提交深挖"), out);
        assertTrue(out.contains("runId="), out);
        assertTrue(out.contains("get_task_status"), "必须告诉模型怎么取结果: " + out);
        assertTrue(elapsed < 1000, "提交应立即返回，实际 " + elapsed + "ms");

        release.countDown();
        // 等后台线程收尾，避免 @TempDir 清理竞态
        var id = out.replaceAll("(?s).*runId=([A-Za-z0-9_-]+).*", "$1");
        awaitTerminal(store, RunId.of(id));
    }

    /** light 保持同步：工具输出里直接有结论。 */
    @Test
    void lightStillRunsSynchronously(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var service = new DiagnosisRunService(brokenPort(), store, new com.jujin.agent.runtime.run.RunCancellations());
        var ability = new DiagnosisAbility(brokenPort(), null, service);

        String out = tool(ability, "deep_diagnosis").invoke(Map.of("codes", "600519")).text();

        assertTrue(out.contains("决策：BUY"), out);
        assertFalse(out.contains("runId="), "light 不该提交 run: " + out);
    }

    // ── run_status 的七态措辞 ───────────────────────────────

    @Test
    void runStatus_distinguishesAllSevenStates() {
        var texts = new java.util.LinkedHashMap<RunStatus, String>();
        for (RunStatus s : RunStatus.values()) texts.put(s, DiagnosisAbility.describe(handle(s)));

        // 每一条都提到自己的状态词
        assertTrue(texts.get(RunStatus.QUEUED).contains("排队中"));
        assertTrue(texts.get(RunStatus.RUNNING).contains("执行中"));
        assertTrue(texts.get(RunStatus.SUCCEEDED).contains("已完成"));
        assertTrue(texts.get(RunStatus.FAILED).contains("失败"));
        assertTrue(texts.get(RunStatus.CANCELLED).contains("已取消"));
        assertTrue(texts.get(RunStatus.INTERRUPTED).contains("被中断"));
        assertTrue(texts.get(RunStatus.SKIPPED).contains("未启动"));

        // 三组最容易混的必须彼此不同
        assertNotEquals(texts.get(RunStatus.QUEUED), texts.get(RunStatus.RUNNING), "排队 ≠ 在跑");
        assertNotEquals(texts.get(RunStatus.CANCELLED), texts.get(RunStatus.INTERRUPTED), "自己停 ≠ 环境弄死");
        assertNotEquals(texts.get(RunStatus.SKIPPED), texts.get(RunStatus.FAILED), "没启动 ≠ 失败");

        // 七条措辞两两不同 —— 任何两条说成同一件事都是假信息
        assertEquals(7, new java.util.HashSet<>(texts.values()).size(), texts.toString());
    }

    /** 失败与中断都要明说"这不是没有风险" —— 这是本项目最在意的一句。 */
    @Test
    void failureAndInterruption_sayItIsNotARiskVerdict() {
        assertTrue(DiagnosisAbility.describe(handle(RunStatus.FAILED)).contains("没有风险"));
        assertTrue(DiagnosisAbility.describe(handle(RunStatus.INTERRUPTED)).contains("没有风险"));
        assertTrue(DiagnosisAbility.describe(handle(RunStatus.SKIPPED)).contains("任何结论"));
    }

    @Test
    void taskStatus_reportsMissingAndMalformedIds(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var tool = taskTool(null, store, "get_task_status");

        assertTrue(tool.invoke(Map.of("runId", "r-does-not-exist")).text().contains("找不到任务"));
        assertTrue(tool.invoke(Map.of("runId", "../etc/passwd")).text().contains("格式不对"));
        assertTrue(tool.invoke(Map.of()).text().contains("缺少 runId"));
    }

    // ── run_result ──────────────────────────────────────────

    @Test
    void runResultReadsBoundedPageAndReportsNonTerminal(@TempDir Path home) throws Exception {
        var objects = new com.jujin.agent.local.storage.object.FileObjectStorage(home);
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var result = new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
            List.of(new DiagnosisResult.AnalystReport("analyst_technical",
                "技术面长文 ".repeat(900), "bullish", 80)),
            "辩论摘要", "计划", "交易方案", "风险摘要",
            BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
        var service = new DiagnosisRunService(port(result), store,
            new com.jujin.agent.runtime.run.RunCancellations(), objects);
        var runId = service.submit("local", "600519", Market.CN, null).id();
        awaitTerminal(store, runId);

        var tool = taskTool(service, store, "get_task_result");
        var page = tool.invoke(Map.of("runId", runId.value(), "maxChars", 100));
        assertEquals(ToolStatus.OK, page.status());
        assertTrue(page.text().contains("nextOffset: 100"), page.text());
        assertTrue(page.text().length() < 2_000, "maxChars 必须真的限流: " + page.text().length());

        var pending = store.create(DiagnosisRunService.KIND, "local", "还没跑完");
        assertTrue(tool.invoke(Map.of("runId", pending.id().value())).text().contains("还没有结束"));
        assertEquals(ToolStatus.FAILED, tool.invoke(Map.of("runId", "r-nope")).status());
        assertEquals(ToolStatus.FAILED, tool.invoke(Map.of("runId", "../x")).status());
        assertEquals(ToolStatus.FAILED, tool.invoke(Map.of()).status());
        assertTrue(tool.invoke(Map.of("runId", runId.value(), "maxChars", "x"))
            .text().contains("必须是整数"));
    }

    @Test
    void runResultFallsBackToSummaryWhenObjectIsMissing(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var service = new DiagnosisRunService(brokenPort(), store,
            new com.jujin.agent.runtime.run.RunCancellations());
        var id = store.create(DiagnosisRunService.KIND, "local", "旧 run").id();
        store.markRunning(id);
        store.finish(id, RunStatus.SUCCEEDED, "旧摘要：BUY", null);

        String out = taskTool(service, store, "get_task_result")
            .invoke(Map.of("runId", id.value())).text();

        assertTrue(out.contains("旧摘要：BUY"), out);
        assertTrue(out.contains("未找到对象存储里的全文"), "回退不能静默冒充完整正文: " + out);
    }

    // ── run_cancel ──────────────────────────────────────────

    /** 取消成功：措辞必须是"结果不再采用"，不能说"已停止执行"（后者暗示算力省了）。 */
    @Test
    void runCancel_saysResultDiscarded_notExecutionStopped(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var blocked = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var service = new DiagnosisRunService(new DiagnosisPort() {
            @Override public DiagnosisResult light(String a, String c, Market m, String s,
                                                   com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return sample();
            }
            @Override public DiagnosisResult full(String a, String c, Market m, String s,
                                                  com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                started.countDown();
                try { blocked.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return sample();
            }
        }, store, new com.jujin.agent.runtime.run.RunCancellations());
        var runId = service.submit("local", "600519", Market.CN, null).id().value();
        assertTrue(started.await(2, TimeUnit.SECONDS), "执行应已开始");

        String out = taskTool(service, store, "cancel_task").invoke(Map.of("runId", runId)).text();

        assertTrue(out.contains("结果不再采用"), out);
        assertFalse(out.contains("已停止执行"), "不能说执行停了——它还在跑: " + out);
        assertEquals(RunStatus.CANCELLED, store.get(RunId.of(runId)).orElseThrow().status());
        blocked.countDown();
    }

    /** 已结束的 run：不是报错，是既成事实 —— 输出要说明它现在是什么状态。 */
    @Test
    void runCancel_onFinishedRun_saysWhyNot(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var service = new DiagnosisRunService(brokenPort(), store,
            new com.jujin.agent.runtime.run.RunCancellations());
        var id = store.create(DiagnosisRunService.KIND, "local", "已完成的深挖").id();
        store.markRunning(id);
        store.finish(id, RunStatus.SUCCEEDED, "结论：BUY", null);

        String out = taskTool(service, store, "cancel_task").invoke(Map.of("runId", id.value())).text();

        assertTrue(out.contains("没有取消"), out);
        assertTrue(out.contains("已完成"), "要说明它现在的状态: " + out);
    }

    @Test
    void runCancel_handlesMissingAndMalformedIds(@TempDir Path home) throws Exception {
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var service = new DiagnosisRunService(brokenPort(), store,
            new com.jujin.agent.runtime.run.RunCancellations());
        var cancel = taskTool(service, store, "cancel_task");

        assertEquals(ToolStatus.FAILED, cancel.invoke(Map.of("runId", "r-nope")).status());
        assertEquals(ToolStatus.FAILED, cancel.invoke(Map.of("runId", "../x")).status());
        assertEquals(ToolStatus.FAILED, cancel.invoke(Map.of()).status());
        assertTrue(cancel.invoke(Map.of("runId", "r-nope")).text().contains("找不到任务"));
        assertTrue(cancel.invoke(Map.of("runId", "../x")).text().contains("格式不对"));
        assertTrue(cancel.invoke(Map.of()).text().contains("缺少 runId"));
    }

    // ── 辅助 ────────────────────────────────────────────────

    private static RunHandle handle(RunStatus status) {
        var t0 = Instant.parse("2026-11-11T01:30:00Z");
        boolean terminal = status.terminal();
        String error = switch (status) {
            case FAILED -> "LLM 超时";
            case INTERRUPTED -> "进程退出";
            case SKIPPED -> "休市日";
            default -> null;
        };
        return new RunHandle(RunId.of("r-1"), DiagnosisRunService.KIND, "local", "深度诊断 600519",
            status, t0, status == RunStatus.QUEUED ? null : t0, terminal ? t0 : null,
            status == RunStatus.RUNNING ? "pm" : null, status == RunStatus.RUNNING ? 12 : 0,
            status == RunStatus.SUCCEEDED ? "决策：BUY" : null, error);
    }

    private static void awaitTerminal(com.jujin.agent.local.storage.db.FileRunStore store, RunId id)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (store.get(id).map(RunHandle::terminal).orElse(false)) return;
            Thread.sleep(10);
        }
        fail("等待 run 终态超时");
    }

    private static com.jujin.agent.runtime.tool.Tool taskTool(
            DiagnosisRunService service, com.jujin.agent.local.storage.db.FileRunStore store, String name) {
        var ability = new BacktestAbility(List.of(), null, null, null, service, store);
        var reg = new com.jujin.agent.runtime.tool.ToolRegistry();
        for (var t : ability.toolsFor(new com.jujin.agent.runtime.tool.AbilityContext(
                "local", "本地账户", "CN", com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP))) {
            reg.register(t);
        }
        var found = reg.get(name);
        assertNotNull(found, "没有工具 " + name);
        return found;
    }

    private static com.jujin.agent.runtime.tool.Tool tool(DiagnosisAbility ability, String name) {
        var reg = new com.jujin.agent.runtime.tool.ToolRegistry();
        for (var t : ability.toolsFor(new com.jujin.agent.runtime.tool.AbilityContext(
                "local", "本地账户", "CN", com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP))) {
            reg.register(t);
        }
        var found = reg.get(name);
        assertNotNull(found, "没有工具 " + name);
        return found;
    }

    private static DiagnosisResult sample() {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
            List.of(), "辩论摘要", "计划", "交易方案", "风险摘要",
            BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
    }

    private static DiagnosisPort brokenPort() {
        return port(sample());
    }

    private static DiagnosisPort port(DiagnosisResult result) {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String a, String c, Market m, String s,
                                                   com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return result;
            }
            @Override public DiagnosisResult full(String a, String c, Market m, String s,
                                                  com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return result;
            }
        };
    }

    private static DiagnosisPort blockingPort(CountDownLatch started, CountDownLatch release) {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String a, String c, Market m, String s,
                                                   com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return sample();
            }
            @Override public DiagnosisResult full(String a, String c, Market m, String s,
                                                  com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return sample();
            }
        };
    }
}
