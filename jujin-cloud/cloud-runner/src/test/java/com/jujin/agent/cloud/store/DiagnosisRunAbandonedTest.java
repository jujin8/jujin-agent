package com.jujin.agent.cloud.store;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.assess.run.DiagnosisRunService;
import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.job.PostgresRunStore;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 失租/放弃的 Diagnosis 执行：只做本地取消，不写共享终态与结果对象（审计 P1-c2）。 */
class DiagnosisRunAbandonedTest {

    private CloudDatabase db;
    private PostgresRunStore runs;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        runs = new PostgresRunStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    private static DiagnosisResult result() {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
            List.of(), "辩论摘要", "计划", "交易方案", "风险摘要",
            BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓",
            null, "[]", false, "");
    }

    private static final class RecordingObjects implements ObjectStoragePort {
        final AtomicInteger puts = new AtomicInteger();
        final AtomicInteger deletes = new AtomicInteger();
        @Override public Optional<byte[]> get(String bucket, String key) { return Optional.empty(); }
        @Override public void put(String bucket, String key, byte[] data, String contentType) {
            puts.incrementAndGet();
        }
        @Override public void delete(String bucket, String key) { deletes.incrementAndGet(); }
        @Override public List<ObjectInfo> list(String bucket, String prefix) { return List.of(); }
    }

    @Test
    void abandonedAtEntryDoesNotMarkRunningOrExecute() {
        var calls = new AtomicInteger();
        DiagnosisPort port = new DiagnosisPort() {
            @Override public DiagnosisResult light(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                throw new UnsupportedOperationException();
            }
            @Override public DiagnosisResult full(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                calls.incrementAndGet();
                return result();
            }
        };
        var objects = new RecordingObjects();
        var service = new DiagnosisRunService(port, runs, new RunCancellations(), objects,
            RunJobDispatch.INLINE);
        var run = runs.create(DiagnosisRunService.KIND, "abandon-entry", "abandon");
        service.executeQueued(run.id(), run.accountId(), "600519", Market.CN, null, () -> true);

        assertEquals(0, calls.get(), "已失租/放弃时不得执行 graph");
        assertEquals(RunStatus.QUEUED, runs.get(run.id()).orElseThrow().status(),
            "进入时放弃不得 markRunning");
        assertEquals(0, objects.puts.get());
    }

    @Test
    void abandonedDuringExecutionDropsResultAndDoesNotWriteTerminalState() {
        var abandoned = new AtomicBoolean(false);
        DiagnosisPort port = new DiagnosisPort() {
            @Override public DiagnosisResult light(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                throw new UnsupportedOperationException();
            }
            @Override public DiagnosisResult full(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                abandoned.set(true);   // 执行期间心跳失租
                return result();
            }
        };
        var objects = new RecordingObjects();
        var service = new DiagnosisRunService(port, runs, new RunCancellations(), objects,
            RunJobDispatch.INLINE);
        var run = runs.create(DiagnosisRunService.KIND, "abandon-mid", "abandon");
        service.executeQueued(run.id(), run.accountId(), "600519", Market.CN, null,
            abandoned::get);

        assertEquals(RunStatus.RUNNING, runs.get(run.id()).orElseThrow().status(),
            "失租后不得写 SUCCEEDED/FAILED/CANCELLED");
        assertEquals(0, objects.puts.get(), "失租后不得写结果对象");
    }

    @Test
    void abandonedExceptionBranchDoesNotWriteFailed() {
        var abandoned = new AtomicBoolean(false);
        DiagnosisPort port = new DiagnosisPort() {
            @Override public DiagnosisResult light(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                throw new UnsupportedOperationException();
            }
            @Override public DiagnosisResult full(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                abandoned.set(true);
                throw new IllegalStateException("模拟 DAG 因失租中断");
            }
        };
        var objects = new RecordingObjects();
        var service = new DiagnosisRunService(port, runs, new RunCancellations(), objects,
            RunJobDispatch.INLINE);
        var run = runs.create(DiagnosisRunService.KIND, "abandon-error", "abandon");
        assertDoesNotThrow(() -> service.executeQueued(run.id(), run.accountId(), "600519",
            Market.CN, null, abandoned::get));

        assertEquals(RunStatus.RUNNING, runs.get(run.id()).orElseThrow().status(),
            "失租后的异常分支不得写 FAILED");
        assertEquals(0, objects.puts.get());
    }

    @Test
    void signalCancelLocalOnlySetsLocalFlagAndChecksOwnership() {
        var cancellations = new RunCancellations();
        DiagnosisPort port = new DiagnosisPort() {
            @Override public DiagnosisResult light(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                throw new UnsupportedOperationException();
            }
            @Override public DiagnosisResult full(String accountId, String code, Market market,
                    String style, DiagnosisEvent.Listener l) {
                return result();
            }
        };
        var service = new DiagnosisRunService(port, runs, cancellations);
        var run = runs.create(DiagnosisRunService.KIND, "local-cancel", "cancel");

        assertFalse(service.signalCancelLocal(run.id(), "other-account"),
            "账户不匹配不得置取消信号");
        assertFalse(cancellations.isCancelled(run.id().value()));

        assertTrue(service.signalCancelLocal(run.id(), run.accountId()));
        assertTrue(cancellations.isCancelled(run.id().value()), "应只置本地取消信号");
        assertEquals(RunStatus.QUEUED, runs.get(run.id()).orElseThrow().status(),
            "signalCancelLocal 不得写 runs 共享状态");
    }
}
