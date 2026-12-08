package com.jujin.agent.scheduler;

import com.jujin.agent.local.storage.db.AccountDatabases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 多副本租约：CAS 认领、续租、过期回收、孤儿重排都不能互相抢活。 */
class ScheduleLeaseTest {

    @Test
    void claimAndLeaseAreExclusiveAndExpire(@TempDir Path dir) throws Exception {
        var store = new ScheduleStore(new AccountDatabases(dir));
        store.create("local", "s1", "晨报", "分析 600519", "0 9 * * 1-5", 1000L);

        assertTrue(store.claimDue("local", "s1", 1000L, "replica-A", 60_000L));
        assertFalse(store.claimDue("local", "s1", 1000L, "replica-B", 60_000L),
            "同一 next_fire_at 只能有一个副本抢到");
        assertTrue(store.renewLease("local", "s1", "replica-A", 60_000L));
        assertFalse(store.renewLease("local", "s1", "replica-B", 60_000L));
        assertEquals(0, store.reclaimExpiredLeases("local", System.currentTimeMillis()));

        // 已被 active lease 占用：即使 next_fire_at=0 也不能被抢
        assertFalse(store.claimDue("local", "s1", 0, "replica-B", 60_000L),
            "active lease 必须阻止第二副本");
    }

    @Test
    void expiredLeaseIsReclaimedAndCanBeClaimedByAnotherReplica(@TempDir Path dir) throws Exception {
        var store = new ScheduleStore(new AccountDatabases(dir));
        store.create("local", "s1", "晨报", "分析 600519", "0 9 * * 1-5", 1000L);
        assertTrue(store.claimDue("local", "s1", 1000L, "replica-A", 1L));
        Thread.sleep(5);

        assertEquals(1, store.reclaimExpiredLeases("local", System.currentTimeMillis()));
        var s = store.get("local", "s1");
        assertTrue(s.nextFireAt() > 0, "回收后必须按 cron 重排");
        assertTrue(store.claimDue("local", "s1", s.nextFireAt(), "replica-B", 60_000L),
            "回收后其他副本应能认领");
    }

    @Test
    void rescheduleOrphansDoesNotStealActiveLease(@TempDir Path dir) {
        var store = new ScheduleStore(new AccountDatabases(dir));
        store.create("local", "s1", "晨报", "分析 600519", "0 9 * * 1-5", 1000L);
        assertTrue(store.claimDue("local", "s1", 1000L, "replica-A", 60_000L));

        assertEquals(0, store.rescheduleOrphans("local",
            cron -> ScheduleStore.nextFireAt(cron, System.currentTimeMillis())),
            "别的副本正在跑，孤儿重排不能抢走");
    }
}
