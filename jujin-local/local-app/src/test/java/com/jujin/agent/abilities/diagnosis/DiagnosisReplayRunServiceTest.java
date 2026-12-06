package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.run.DiagnosisReplayRunService;

import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.assess.engine.DiagnosisReplayPort;
import com.jujin.agent.assess.engine.DiagnosisReplayService;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.db.FileRunStore;
import com.jujin.agent.storage.object.FileObjectStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LLM 重放的异步编排：提交即返回、预算先算、取消能停、结果按账户隔离。
 *
 * <p>用假的重放端口（不调模型）测编排本身；逐日 DAG 的执行由 assess 负责。
 */
class DiagnosisReplayRunServiceTest {

    private static final LocalDate FROM = LocalDate.of(2026, 10, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 18);

    /** 假端口：固定天数，可按需要慢跑/抛错。 */
    private static class FakeReplay implements DiagnosisReplayPort {
        final int days;
        final long sleepMs;
        final boolean boom;

        FakeReplay(int days, long sleepMs, boolean boom) {
            this.days = days;
            this.sleepMs = sleepMs;
            this.boom = boom;
        }

        @Override public int plannedDays(String code, Market market, LocalDate from, LocalDate to) {
            return days;
        }

        @Override public DiagnosisReplayService.ReplayStats run(String code, Market market,
                LocalDate from, LocalDate to, StepSink sink) {
            if (boom) throw new IllegalStateException("provider 挂了");
            var results = new ArrayList<DiagnosisReplayService.ReplayResult>();
            for (int i = 0; i < days; i++) {
                if (sink != null && !sink.beforeDay(i, days, from.plusDays(i))) break;
                if (sleepMs > 0) {
                    try { Thread.sleep(sleepMs); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                results.add(new DiagnosisReplayService.ReplayResult(from.plusDays(i), Decision.BUY,
                    60, 50, BigDecimal.TEN, BigDecimal.valueOf(11), BigDecimal.ONE, true));
                if (sink != null) sink.afterDay(i + 1, days, from.plusDays(i));
            }
            int n = results.size();
            return new DiagnosisReplayService.ReplayStats(n, n, 0,
                n > 0 ? 1.0 : 0, 0.1, 0.1, 0, results);
        }
    }

    private record Fixture(DiagnosisReplayRunService service, RunStore runs) {}

    private static Fixture fixture(Path home, DiagnosisReplayPort replay) {
        var runs = new FileRunStore(home);
        return new Fixture(new DiagnosisReplayRunService(replay, runs, new RunCancellations(),
            new FileObjectStorage(home)), runs);
    }

    /** 15s 上限：CI（覆盖率 agent + 共享 runner）下 4s 会抖，本地空跑只需 0.2s。 */
    private static RunHandle awaitTerminal(RunStore runs, RunId id) throws Exception {
        for (int i = 0; i < 1500; i++) {
            var h = runs.get(id).orElseThrow();
            if (h.terminal()) return h;
            Thread.sleep(10);
        }
        fail("run 在 15s 内没有结束: " + id);
        return null;
    }

    @Test
    void submitReturnsImmediatelyAndWritesResultAfterCompletion(@TempDir Path home) throws Exception {
        var f = fixture(home, new FakeReplay(3, 0, false));
        var request = new DiagnosisReplayRunService.Request(Market.CN,
            List.of("600519", "000858"), FROM, TO);

        var submission = f.service().submit("acc-a", request);

        assertEquals(RunStatus.QUEUED, submission.handle().status(), "提交必须立即返回，不等执行");
        assertEquals(6, submission.estimate().diagnoses());
        assertEquals(180, submission.estimate().estimatedLlmCalls());

        var done = awaitTerminal(f.runs(), submission.handle().id());
        assertEquals(RunStatus.SUCCEEDED, done.status(), done.error());
        assertTrue(done.summary().contains("2 只"), done.summary());
        assertTrue(done.summary().contains("6 次诊断"), done.summary());

        var result = f.service().result("acc-a", submission.handle().id()).orElseThrow();
        assertEquals(2, ((List<?>) result.get("stocks")).size());
        assertEquals(6, ((Number) result.get("totalRuns")).intValue());
        assertEquals("CN", result.get("market"));

        assertTrue(f.service().result("acc-b", submission.handle().id()).isEmpty(),
            "结果必须按账户隔离");
        assertFalse(f.service().cancel("acc-b", submission.handle().id()), "别人的 run 不能取消");
    }

    @Test
    void budgetIsEnforcedBeforeCreatingAnyRun(@TempDir Path home) {
        var f = fixture(home, new FakeReplay(30, 0, false));
        var request = new DiagnosisReplayRunService.Request(Market.CN,
            List.of("a", "b", "c"), FROM, TO); // 3 × 30 = 90 > 60

        var ex = assertThrows(IllegalArgumentException.class, () -> f.service().submit("acc-a", request));
        assertTrue(ex.getMessage().contains("预算"), ex.getMessage());
        assertTrue(f.runs().recent("acc-a", 10).isEmpty(), "超预算不能先落一条 QUEUED run");
    }

    @Test
    void cancelStopsBeforeTheNextTradingDayAndDiscardsResult(@TempDir Path home) throws Exception {
        var f = fixture(home, new FakeReplay(30, 50, false));
        var submission = f.service().submit("acc-a", new DiagnosisReplayRunService.Request(
            Market.CN, List.of("600519"), FROM, TO));
        var id = submission.handle().id();

        // 等它真的开始跑，再取消（否则取消的是 QUEUED，覆盖不到执行边界）
        for (int i = 0; i < 100; i++) {
            if (f.runs().get(id).orElseThrow().status() == RunStatus.RUNNING) break;
            Thread.sleep(5);
        }
        assertTrue(f.service().cancel("acc-a", id));

        var done = awaitTerminal(f.runs(), id);
        assertEquals(RunStatus.CANCELLED, done.status());
        assertTrue(f.service().result("acc-a", id).isEmpty(), "取消之后的结果一律作废");
    }

    @Test
    void executionFailureBecomesFailedRunWithReason(@TempDir Path home) throws Exception {
        var f = fixture(home, new FakeReplay(3, 0, true));
        var submission = f.service().submit("acc-a", new DiagnosisReplayRunService.Request(
            Market.CN, List.of("600519"), FROM, TO));

        var done = awaitTerminal(f.runs(), submission.handle().id());
        assertEquals(RunStatus.FAILED, done.status());
        assertTrue(done.error().contains("provider 挂了"), done.error());
        assertTrue(f.service().result("acc-a", submission.handle().id()).isEmpty());
    }

    @Test
    void invalidRangesAreRejected(@TempDir Path home) {
        var f = fixture(home, new FakeReplay(3, 0, false));
        assertThrows(IllegalArgumentException.class, () -> f.service().submit("acc-a",
            new DiagnosisReplayRunService.Request(Market.CN, List.of("600519"), TO, FROM)));
        assertThrows(IllegalArgumentException.class, () -> f.service().submit("acc-a",
            new DiagnosisReplayRunService.Request(Market.CN, List.of(), FROM, TO)));
    }
}
