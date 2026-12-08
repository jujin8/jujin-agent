package com.jujin.agent.local.storage.db;

import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/**
 * run 文件存储的三条硬性质：**原子写、终态不回退、重启不撒谎**。
 *
 * <p>这些不是"实现细节"的测试 —— 它们各自对应一次会误导人的失败：
 * 半截文件让"那次跑到哪了"永久丢失；终态回退让账本说谎；
 * 残留 RUNNING 让界面上挂着一个"进行中 3 天"的 run。
 */
class FileRunStoreTest {

    private static final Instant T0 = Instant.parse("2026-11-11T01:30:00Z");

    private static FileRunStore store(Path home) {
        return new FileRunStore(home, Clock.fixed(T0, ZoneOffset.UTC));
    }

    @Test
    void create_writesQueuedRunUnderRuntimeRuns(@TempDir Path home) throws Exception {
        var store = store(home);
        var h = store.create("diagnosis.full", "local", "诊断 600519");

        assertEquals(RunStatus.QUEUED, h.status());
        assertNull(h.startedAt(), "尚未执行不应有开始时间");
        var file = home.resolve("runtime/runs").resolve(h.id().value() + ".json");
        assertTrue(Files.isRegularFile(file), "一条 run 一个文件: " + file);
        assertEquals(h, store.get(h.id()).orElseThrow(), "写出去要能原样读回");
    }

    @Test
    void markRunning_setsStartedAt_andIsIdempotent(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();

        store.markRunning(id);
        var once = store.get(id).orElseThrow();
        assertEquals(RunStatus.RUNNING, once.status());
        assertNotNull(once.startedAt());

        store.markRunning(id);          // 幂等：重复调用不报错、不改时间
        assertEquals(once.startedAt(), store.get(id).orElseThrow().startedAt());
    }

    @Test
    void progress_persistsStepAndCounts(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();
        store.markRunning(id);

        store.progress(id, "analysts", 3);

        var h = store.get(id).orElseThrow();
        assertEquals("analysts", h.currentStep());
        assertEquals(3, h.stepsDone());
    }

    /** 进度只增不减：乱序到达的旧进度不该把界面往回拨。 */
    @Test
    void progress_neverGoesBackwards(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();
        store.markRunning(id);

        store.progress(id, "pm", 9);
        store.progress(id, "plan", 2);

        assertEquals(9, store.get(id).orElseThrow().stepsDone());
    }

    @Test
    void finish_terminalIsFinal(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();
        store.markRunning(id);

        store.finish(id, RunStatus.SUCCEEDED, "结论：HOLD", null);

        var h = store.get(id).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, h.status());
        assertNotNull(h.finishedAt());
        // 终态诈尸一律拒绝 —— 账本不能说谎
        assertThrows(IllegalStateException.class,
            () -> store.finish(id, RunStatus.FAILED, null, "事后追认失败"));
    }

    @Test
    void finish_failedRequiresReason(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();
        store.markRunning(id);

        assertThrows(IllegalArgumentException.class,
            () -> store.finish(id, RunStatus.FAILED, null, "  "));
    }

    @Test
    void finish_rejectsNonTerminalStatus(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();
        assertThrows(IllegalArgumentException.class,
            () -> store.finish(id, RunStatus.RUNNING, null, null));
    }

    /** 前置检查拦下时：QUEUED 可以直接 SKIPPED —— 它没启动，不是失败。 */
    @Test
    void queued_canBeSkippedWithoutRunning(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "t").id();

        store.finish(id, RunStatus.SKIPPED, null, "休市日，未启动");

        var h = store.get(id).orElseThrow();
        assertEquals(RunStatus.SKIPPED, h.status());
        assertFalse(h.status().executed(), "没启动 ≠ 跑过");
    }

    // ── 取消（S1b：结果作废，不打断执行）──────────────────

    @Test
    void cancel_movesRunningToCancelled_withReason(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "跑到一半用户点了停止").id();
        store.markRunning(id);

        assertTrue(store.cancel(id, "用户点了停止"));

        var h = store.get(id).orElseThrow();
        assertEquals(RunStatus.CANCELLED, h.status());
        assertTrue(h.error().contains("用户点了停止"), h.error());
        assertNotNull(h.finishedAt());
        assertFalse(h.status().executed(), "取消不算跑过");
    }

    /** QUEUED 也能取消：还没轮到就放弃，同样是取消，不是失败。 */
    @Test
    void cancel_worksOnQueuedRun(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "排队中放弃").id();

        assertTrue(store.cancel(id, null));
        assertEquals(RunStatus.CANCELLED, store.get(id).orElseThrow().status());
        assertNotNull(store.get(id).orElseThrow().error(), "没给理由也要写一句默认原因");
    }

    /** 已终态再取消：返回 false，不抛、不改状态（调用方据此回 409，而不是当故障）。 */
    @Test
    void cancel_onTerminalReturnsFalse(@TempDir Path home) {
        var store = store(home);
        var id = store.create("k", "local", "已成功").id();
        store.markRunning(id);
        store.finish(id, RunStatus.SUCCEEDED, "ok", null);

        assertFalse(store.cancel(id, "晚了"));
        assertEquals(RunStatus.SUCCEEDED, store.get(id).orElseThrow().status());
        assertFalse(store.cancel(RunId.of("r-missing"), null), "不存在也返回 false");
    }

    /** **重启不撒谎**：残留的 RUNNING 必须在启动时被改写成 INTERRUPTED。 */
    @Test
    void interruptLeftovers_rewritesLeftoverRuns(@TempDir Path home) {
        var first = store(home);
        var running = first.create("k", "local", "跑到一半进程挂了").id();
        first.markRunning(running);
        var queued = first.create("k", "local", "还没轮到").id();

        // 模拟重启：新实例、同一目录
        var second = store(home);
        assertEquals(2, second.nonTerminal().size(), "重启前应能看到两条残留");
        assertEquals(2, second.interruptLeftovers(null));

        assertEquals(RunStatus.INTERRUPTED, second.get(running).orElseThrow().status());
        assertEquals(RunStatus.INTERRUPTED, second.get(queued).orElseThrow().status());
        assertTrue(second.nonTerminal().isEmpty(), "改写后不应再有非终态");
        assertNotNull(second.get(running).orElseThrow().error(), "中断也要写原因");
    }

    @Test
    void recent_filtersByAccount_andNewestFirst(@TempDir Path home) {
        var store = store(home);
        store.create("k", "local", "a");
        store.create("k", "other", "b");

        assertEquals(1, store.recent("local", 10).size());
        assertEquals(2, store.recent(null, 10).size(), "accountId 为空表示不限");
        assertEquals(1, store.recent(null, 1).size(), "limit 是硬上限");
    }

    /** 坏文件不能让整张列表消失 —— 跳过并留痕。 */
    @Test
    void corruptFile_isSkippedNotThrown(@TempDir Path home) throws Exception {
        var store = store(home);
        var good = store.create("k", "local", "好记录");
        var dir = home.resolve("runtime/runs");
        Files.writeString(dir.resolve("r-broken-abc.json"), "{ 这不是 JSON");

        assertTrue(store.get(RunId.of("r-broken-abc")).isEmpty());
        assertEquals(1, store.recent("local", 10).size());
        assertEquals(good.id(), store.recent("local", 10).get(0).id());
    }
}
