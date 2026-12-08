package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.context.ContextRebuild;
import com.jujin.agent.runtime.core.AgentMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 下一轮如何从 {@code context_rebuild=required} 进入有界交接，以及失败上限。 */
class TurnRunnerContextRebuildTest {

    private static final String ACC = "local";
    private static final String SID = "s-rebuild";

    private static TurnRunner runner(SessionStore store) {
        return new TurnRunner(store, new SessionHub(store), true, 48_000, null, 0, 0,
            new InMemoryTurnLeaseStore());
    }

    private static void required(SessionRecorder rec, int before, int after) {
        rec.progress("context_rebuild", ContextRebuild.data(
            ContextRebuild.Status.required(before, after)));
    }

    @Test
    void requiredTurnUsesBoundedHandoffAndWritesCompleted(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, SID, null);
        rec.progress("context_digest", Map.of("coversUpTo", 0,
            "text", "用户关注 300750，旧结论保留"));
        rec.message("user", "旧问题 " + "x".repeat(2_000));
        rec.message("assistant", "旧回答 " + "y".repeat(2_000));
        required(rec, 30_000, 30_000);

        var seen = new ArrayList<AgentMessage>();
        var rebuilding = new ArrayList<Boolean>();
        var attempts = new ArrayList<Integer>();
        var result = runner(store).run(ACC, SID, ctx -> {
            seen.addAll(ctx.history());
            rebuilding.add(ctx.rebuilding());
            attempts.add(ctx.rebuildAttempt());
            return "完成";
        }, null);

        assertTrue(result.ok(), result.error());
        assertEquals(List.of(true), rebuilding);
        assertEquals(List.of(1), attempts, "第一次重建 attempt 应为 1");
        assertTrue(ContextRebuild.chars(seen) <= ContextRebuild.HANDOFF_MAX_CHARS);
        assertTrue(seen.get(0).text().contains("上下文已重建"));
        var states = store.events(ACC, SID).stream()
            .filter(e -> "context_rebuild".equals(e.type()))
            .map(e -> String.valueOf(e.data().get("state"))).toList();
        assertTrue(states.contains("rebuilding"), states.toString());
        assertTrue(states.contains("completed"), states.toString());
        var last = ContextRebuild.status(store.events(ACC, SID));
        assertEquals(ContextRebuild.State.COMPLETED, last.state());
    }

    @Test
    void repeatedFailuresAreBoundedAndDoNotCallBodyAgain(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, SID, null);
        required(rec, 20_000, 20_000);

        var calls = new AtomicInteger();
        var runner = runner(store);
        for (int i = 0; i < ContextRebuild.MAX_ATTEMPTS; i++) {
            var result = runner.run(ACC, SID, ctx -> {
                calls.incrementAndGet();
                return "失败";
            }, null, v -> "上下文仍超预算");
            assertFalse(result.ok());
        }
        assertEquals(ContextRebuild.MAX_ATTEMPTS, calls.get());

        var blocked = runner.run(ACC, SID, ctx -> {
            calls.incrementAndGet();
            return "不该执行";
        }, null);

        assertFalse(blocked.ok());
        assertTrue(blocked.error().contains("自动重建已停止"), blocked.error());
        assertEquals(ContextRebuild.MAX_ATTEMPTS, calls.get(), "达到上限后不能再调 body");
        assertTrue(ContextRebuild.status(store.events(ACC, SID)).blocked());
    }

    @Test
    void successfulRebuildWithoutTurnExecutionIsStillCompleted(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, SID, null);
        required(rec, 10_000, 10_000);

        runner(store).run(ACC, SID, ctx -> "成功", null);

        assertEquals(ContextRebuild.State.COMPLETED,
            ContextRebuild.status(store.events(ACC, SID)).state());
    }
}
