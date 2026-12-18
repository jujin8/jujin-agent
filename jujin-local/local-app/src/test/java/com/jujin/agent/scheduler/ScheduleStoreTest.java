package com.jujin.agent.scheduler;

import com.jujin.agent.storage.cron.CronDelay;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.local.storage.db.AccountDatabases;

/**
 * 用户定时任务的存储与**认领语义**。
 *
 * <p>核心风险不是 CRUD，而是**重复触发**：同一条任务被两个实例各跑一次，
 * 用户会收到两条一样的消息、多花一份 LLM。所以这里重点测 CAS 认领。
 */
class ScheduleStoreTest {

    private static final String ACC = "local";

    private ScheduleStore store(Path dir) {
        var dbs = new AccountDatabases(dir);
        return new ScheduleStore(dbs);
    }

    @Test
    void createListAndCancel(@TempDir Path dir) {
        var s = store(dir);
        long next = System.currentTimeMillis() + 60_000;
        var created = s.create(ACC, "sch-1", "晨报", "分析 600519", "0 9 * * 1-5", next);
        assertEquals("晨报", created.name());
        assertEquals(next, created.nextFireAt());
        assertFalse(created.paused());

        assertEquals(1, s.list(ACC).size());
        assertTrue(s.delete(ACC, "sch-1"));
        assertTrue(s.list(ACC).isEmpty());
    }

    /** 到期查询只看到点且未暂停的。 */
    @Test
    void dueOnlyReturnsMatured(@TempDir Path dir) {
        var s = store(dir);
        long now = System.currentTimeMillis();
        s.create(ACC, "due", "到期", "p", "0 9 * * *", now - 1000);
        s.create(ACC, "future", "未到", "p", "0 9 * * *", now + 3_600_000);
        var due = s.due(ACC, now);
        assertEquals(1, due.size());
        assertEquals("due", due.get(0).id());
    }

    /** **CAS 认领**：只有第一次抢到，第二次必须失败（防重复触发）。 */
    @Test
    void claimIsCompareAndSwap(@TempDir Path dir) {
        var s = store(dir);
        long next = System.currentTimeMillis() + 60_000;
        s.create(ACC, "sch-2", "任务", "p", "0 9 * * *", next);

        assertTrue(s.claimDue(ACC, "sch-2", next), "第一次认领必须成功");
        assertFalse(s.claimDue(ACC, "sch-2", next), "第二次认领必须失败（已被抢走）");
        assertEquals(0, s.get(ACC, "sch-2").nextFireAt(), "认领后置空，等 finish 重排");
    }

    /** 暂停的任务不可认领。 */
    @Test
    void pausedIsNotClaimable(@TempDir Path dir) {
        var s = store(dir);
        long next = System.currentTimeMillis() + 60_000;
        s.create(ACC, "sch-3", "任务", "p", "0 9 * * *", next);
        s.setPaused(ACC, "sch-3", true, 0);
        assertFalse(s.claimDue(ACC, "sch-3", next));
        assertTrue(s.due(ACC, System.currentTimeMillis() + 7_200_000).isEmpty());
    }

    /** 崩溃兜底：已认领未重排（nextFireAt=0）的任务能被重排而非永久停摆。 */
    @Test
    void orphanIsRescheduled(@TempDir Path dir) {
        var s = store(dir);
        long next = System.currentTimeMillis() + 60_000;
        s.create(ACC, "sch-4", "任务", "p", "0 9 * * *", next);
        assertTrue(s.claimDue(ACC, "sch-4", next));           // 模拟"认领后进程死了"
        assertEquals(0, s.get(ACC, "sch-4").nextFireAt());

        int n = s.rescheduleOrphans(ACC, cron -> next);
        assertEquals(1, n);
        assertEquals(next, s.get(ACC, "sch-4").nextFireAt(), "孤儿必须被重排");
    }

    /** finish 记录结果并排下一次（失败也要排，否则永久停摆）。 */
    @Test
    void finishRecordsAndReschedules(@TempDir Path dir) {
        var s = store(dir);
        long next = System.currentTimeMillis() + 60_000;
        s.create(ACC, "sch-5", "任务", "p", "0 9 * * *", next);
        s.claimDue(ACC, "sch-5", next);
        long after = next + 86_400_000;
        s.finish(ACC, "sch-5", after, false, "boom");

        var got = s.get(ACC, "sch-5");
        assertEquals(after, got.nextFireAt());
        assertEquals("failed", got.lastStatus());
        assertEquals("boom", got.lastError());
    }

    // ── 运行状态机 ────────────────────────────────────────────

    /** 先落 running 行再干活：崩溃时库里才有痕迹可收。 */
    @Test
    void beginRunLeavesRunningRow(@TempDir Path dir) {
        var s = store(dir);
        s.beginRun(ACC, "run-1", "sch-1", System.currentTimeMillis());
        var runs = s.runs(ACC, "sch-1", 10);
        assertEquals(1, runs.size());
        assertEquals("running", runs.get(0).status());
        assertTrue(runs.get(0).heartbeatAt() > 0, "必须有初始心跳");
    }

    /** **僵尸回收**：心跳超时的 running 行 → interrupted，返回所属 schedule。 */
    @Test
    void zombieRunIsReclaimed(@TempDir Path dir) {
        var s = store(dir);
        long longAgo = System.currentTimeMillis() - 3_600_000;
        s.beginRun(ACC, "run-old", "sch-old", longAgo);
        s.closeRun(ACC, "run-ok", "ok", true, "fine", null, false, null);

        var reclaimed = s.reclaimZombieRuns(ACC, System.currentTimeMillis() - 300_000);
        assertEquals(List.of("sch-old"), reclaimed, "只回收心跳超时的 running 行");
        assertEquals("interrupted", s.runs(ACC, "sch-old", 10).get(0).status());
    }

    /** 心跳新鲜的不能被误回收（长任务也可能健康）。 */
    @Test
    void freshHeartbeatIsNotReclaimed(@TempDir Path dir) {
        var s = store(dir);
        s.beginRun(ACC, "run-live", "sch-live", System.currentTimeMillis());
        var reclaimed = s.reclaimZombieRuns(ACC, System.currentTimeMillis() - 300_000);
        assertTrue(reclaimed.isEmpty(), "心跳还新 —— 说明另一个实例正在跑，绝不能判死");
        assertEquals("running", s.runs(ACC, "sch-live", 10).get(0).status());
    }

    // ── cron ────────────────────────────────────────────────

    @Test
    void cronComputesNextFire() {
        // 2026-11-06 是周五；从 08:00 看 09:00 → 1 小时
        var now = LocalDateTime.of(2026, 11, 6, 8, 0);
        long ms = CronDelay.msUntilNext("0 9 * * 1-5", now);
        assertEquals(60 * 60 * 1000L, ms);

        // 周一 09:00 之后的下一次 = 周二 09:00
        var mondayAfter = LocalDateTime.of(2026, 11, 9, 10, 0);
        assertEquals(23 * 60 * 60 * 1000L, CronDelay.msUntilNext("0 9 * * 1-5", mondayAfter));
    }

    /** 星期范围里带 7（周日）必须按含周日处理，不能被全局替换成 0 搞坏范围。 */
    @Test
    void cronDayOfWeekRangesIncludingSeven() {
        var fridayMorning = LocalDateTime.of(2026, 11, 6, 8, 0);
        assertEquals(60 * 60 * 1000L, CronDelay.msUntilNext("0 9 * * 1-7", fridayMorning));
        assertEquals(60 * 60 * 1000L, CronDelay.msUntilNext("0 9 * * 5-7", fridayMorning));
        assertEquals(60 * 60 * 1000L, CronDelay.msUntilNext("0 9 * * 6-7",
            LocalDateTime.of(2026, 11, 7, 8, 0)), "周六 08:00 → 周六 09:00");
        // 单独 7 = 周日；周五 10:00 → 周日 09:00 = 47 小时
        assertEquals(47 * 60 * 60 * 1000L,
            CronDelay.msUntilNext("0 9 * * 7", LocalDateTime.of(2026, 11, 6, 10, 0)));
        // 逗号混排范围
        assertEquals(60 * 60 * 1000L, CronDelay.msUntilNext("0 9 * * 1,5-7", fridayMorning));
    }

    /** 解析不了必须返回 -1（调用方据此拒绝），不能猜一个时间。 */
    @Test
    void badCronIsRejected() {
        var now = LocalDateTime.of(2026, 11, 6, 8, 0);
        assertEquals(-1, CronDelay.msUntilNext("bad", now));
        assertEquals(-1, CronDelay.msUntilNext("99 9 * * 1-5", now));    // 分越界
        assertEquals(-1, CronDelay.msUntilNext("0 9 * *", now));         // 字段不足
        assertEquals(-1, CronDelay.msUntilNext("0 9 1 * *", now), "不支持日字段时不能静默按每天执行");
        assertEquals(-1, CronDelay.msUntilNext("0 9 * 1 *", now), "不支持月字段时不能静默按每月执行");
        assertEquals(-1, CronDelay.msUntilNext("0 9 * * 5-1", now), "倒置范围非法");
    }
    @Test
    void cronAndNextFireUseExplicitBusinessZoneNotJvmDefault() {
        var original = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            var instant = java.time.Instant.parse("2026-11-06T00:00:00Z"); // 上海周五 08:00
            assertEquals(3_600_000L,
                CronDelay.msUntilNext("0 9 * * 1-5", instant,
                    com.jujin.agent.storage.MarketTime.CN_ZONE),
                "cron 必须按显式业务时区解释，不能跟随 JVM 默认 UTC");
            assertEquals(instant.toEpochMilli() + 3_600_000L,
                com.jujin.agent.scheduler.rules.SchedulerRules.nextFireAt("0 9 * * 1-5", instant.toEpochMilli()),
                "nextFireAt 必须基于传入 nowMs 与业务时区计算");
            var fridayAfter = java.time.Instant.parse("2026-11-06T01:00:01Z");
            assertEquals(24 * 3_600_000L - 1_000L,
                CronDelay.msUntilNext("0 9 * * *", fridayAfter,
                    com.jujin.agent.storage.MarketTime.CN_ZONE));
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void failureBackoffAndAutoDisable(@TempDir Path dir) {
        var s = store(dir);
        long now = System.currentTimeMillis();
        long next = now + 60_000;
        s.create(ACC, "sch-fail", "失败退避", "p", "0 9 * * *", next);

        assertTrue(s.claimDue(ACC, "sch-fail", next));
        s.finish(ACC, "sch-fail", ScheduleStore.retryAt(1, now), false, "503");
        var first = s.get(ACC, "sch-fail");
        assertEquals(1, first.failureCount());
        assertFalse(first.paused());
        assertEquals(now + ScheduleStore.BACKOFF_STEP_MS, first.nextFireAt());

        assertTrue(s.claimDue(ACC, "sch-fail", first.nextFireAt()));
        s.finish(ACC, "sch-fail", ScheduleStore.retryAt(2, now), false, "503");
        var second = s.get(ACC, "sch-fail");
        assertEquals(2, second.failureCount());
        assertFalse(second.paused());

        assertTrue(s.claimDue(ACC, "sch-fail", second.nextFireAt()));
        s.finish(ACC, "sch-fail", ScheduleStore.retryAt(3, now), false, "503");
        var third = s.get(ACC, "sch-fail");
        assertEquals(3, third.failureCount());
        assertTrue(third.paused(), "连续失败达到上限必须自动停用");
        assertEquals(0, third.nextFireAt());
        assertTrue(s.due(ACC, now + 7 * 24 * 3600_000L).stream()
            .noneMatch(x -> "sch-fail".equals(x.id())), "停用任务不能再被 due 扫到");
        assertTrue((Boolean) s.describe(third).get("autoDisabled"));

        assertTrue(s.setPaused(ACC, "sch-fail", false, next));
        assertEquals(0, s.get(ACC, "sch-fail").failureCount(), "恢复必须清零连续失败");
        assertFalse(s.get(ACC, "sch-fail").paused());
    }

    @Test
    void retryBackoffIsBounded() {
        assertEquals(5_000, ScheduleStore.retryAt(1, 1000) - 1000);
        assertEquals(10_000, ScheduleStore.retryAt(2, 1000) - 1000);
        assertEquals(0, ScheduleStore.retryAt(3, 1000));
        assertEquals(0, ScheduleStore.retryAt(99, 1000));
    }

}
