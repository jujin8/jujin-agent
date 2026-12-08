package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.harness.loop.AsyncSlotStore;
import com.jujin.freeway.db.Database;

/** 跨副本全局异步并发槽（2 个）；空槽/过期槽可被抢占。 */
public final class PostgresAsyncSlotStore implements AsyncSlotStore {

    private final Database db;
    private final int capacity;

    public PostgresAsyncSlotStore(CloudDatabase database, int capacity) {
        this.db = database.db();
        this.capacity = Math.max(1, capacity);
    }

    @Override
    public int tryAcquire(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        long expires = now + Math.max(1, ttlMs);
        for (int i = 0; i < capacity; i++) {
            var n = db.query("UPDATE cloud_async_slot SET owner = ?, expires_at = ? "
                    + "WHERE slot_no = ? AND (owner IS NULL OR expires_at <= ?) "
                    + "RETURNING slot_no", owner, expires, i, now).one(Integer.class);
            if (n.isPresent()) return n.get();
        }
        return -1;
    }

    @Override
    public void release(int slot, String owner) {
        db.execute("UPDATE cloud_async_slot SET owner = NULL, expires_at = 0 "
            + "WHERE slot_no = ? AND owner = ?", slot, owner);
    }

    @Override
    public boolean touch(int slot, String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_async_slot SET expires_at = ? "
                + "WHERE slot_no = ? AND owner = ? AND expires_at > ?",
            now + Math.max(1, ttlMs), slot, owner, now).rows() > 0;
    }
}
