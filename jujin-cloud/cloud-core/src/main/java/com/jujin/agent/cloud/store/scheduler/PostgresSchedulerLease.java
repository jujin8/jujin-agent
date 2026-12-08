package com.jujin.agent.cloud.store.scheduler;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.scheduler.port.SchedulerLeasePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Optional;

/**
 * 基础设施调度的副本级选主租约。
 *
 * <p>CAS 与 {@code cloud_archive_lease} 相同：一条 upsert 的 WHERE 就是"只有过期
 * 或当前 owner 才能续/抢"；不开事务，避免 Freeway 的跨线程事务守卫。
 */
public final class PostgresSchedulerLease implements SchedulerLeasePort {

    private static final String DEFAULT_LEASE_ID = "infrastructure";

    private final Database db;
    private final String leaseId;

    @Inject
    public PostgresSchedulerLease(CloudDatabase database) {
        this(database, DEFAULT_LEASE_ID);
    }

    /** 测试可传独立 leaseId，避免多个用例共用同一行。 */
    public PostgresSchedulerLease(CloudDatabase database, String leaseId) {
        this.db = database.db();
        this.leaseId = leaseId;
    }

    @Override
    public boolean tryAcquire(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        long expires = now + Math.max(1, ttlMs);
        return db.query("INSERT INTO cloud_scheduler_lease(lease_id, owner, expires_at) "
                + "VALUES (?, ?, ?) "
                + "ON CONFLICT (lease_id) DO UPDATE SET owner = EXCLUDED.owner, "
                + "expires_at = EXCLUDED.expires_at "
                + "WHERE cloud_scheduler_lease.expires_at <= ? "
                + "OR cloud_scheduler_lease.owner = ? RETURNING owner",
            leaseId, owner, expires, now, owner).one(String.class).isPresent();
    }

    @Override
    public boolean renew(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_scheduler_lease SET expires_at = ? "
                + "WHERE lease_id = ? AND owner = ? AND expires_at > ?",
            now + Math.max(1, ttlMs), leaseId, owner, now).rows() > 0;
    }

    @Override
    public void release(String owner) {
        db.execute("UPDATE cloud_scheduler_lease SET expires_at = 0 "
            + "WHERE lease_id = ? AND owner = ?", leaseId, owner);
    }

    @Override
    public Optional<String> owner() {
        return db.query("SELECT owner FROM cloud_scheduler_lease "
                + "WHERE lease_id = ? AND expires_at > ?",
            leaseId, System.currentTimeMillis()).one(String.class);
    }
}
