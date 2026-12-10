package com.jujin.agent.scheduler;

import com.jujin.agent.abilities.automation.AutomationAbility;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.local.storage.db.AccountDatabases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 删除任务要归档 automation session，不能物理删历史；恢复要重置失败计数。 */
class ScheduleServiceTest {
    private static final String ACC = "local";

    @Test
    void cancelArchivesAutomationSessionAndResumeResetsFailures(@TempDir Path dir) {
        var schedules = new ScheduleStore(new AccountDatabases(dir));
        var sessions = new SessionStore(new FileSessionRepository(dir));
        long next = System.currentTimeMillis() + 60_000;
        schedules.create(ACC, "sch-1", "晨报", "分析", "0 9 * * *", next);
        new SessionRecorder(sessions, ACC, ScheduleRunner.sessionId("sch-1"), null)
            .message("assistant", "历史产物");
        var service = new ScheduleService(schedules, sessions);

        assertTrue(service.cancel(ACC, "sch-1"));
        assertTrue(sessions.exists(ACC, ScheduleRunner.sessionId("sch-1")), "归档不是物理删除");
        assertFalse(sessions.visible(ACC, ScheduleRunner.sessionId("sch-1")));
        assertEquals(1, sessions.messages(ACC, ScheduleRunner.sessionId("sch-1")).size());
    }

    @Test
    void runReportsMissingTaskAndUnsupportedRuntime(@TempDir Path dir) {
        var schedules = new ScheduleStore(new AccountDatabases(dir));
        var service = new ScheduleService(schedules);

        assertEquals(AutomationAbility.Schedules.RunOutcome.NOT_FOUND,
            service.run(ACC, "missing").outcome());
        schedules.create(ACC, "sch-run", "任务", "p", "0 9 * * *",
            System.currentTimeMillis() + 60_000);
        assertEquals(AutomationAbility.Schedules.RunOutcome.UNSUPPORTED,
            service.run(ACC, "sch-run").outcome(),
            "没有 runner/accounts 时必须明确不支持，不能假装已提交");
    }

    @Test
    void resumeClearsFailureCount(@TempDir Path dir) {
        var schedules = new ScheduleStore(new AccountDatabases(dir));
        long next = System.currentTimeMillis() + 60_000;
        schedules.create(ACC, "sch-2", "任务", "p", "0 9 * * *", next);
        schedules.claimDue(ACC, "sch-2", next);
        schedules.finish(ACC, "sch-2", ScheduleStore.retryAt(1, System.currentTimeMillis()),
            false, "once");

        var service = new ScheduleService(schedules);
        assertTrue(service.resume(ACC, "sch-2"));
        var s = schedules.get(ACC, "sch-2");
        assertFalse(s.paused());
        assertEquals(0, s.failureCount());
    }
}
