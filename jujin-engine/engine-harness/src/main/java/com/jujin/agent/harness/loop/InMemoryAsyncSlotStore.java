package com.jujin.agent.harness.loop;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** 单进程并发槽（local profile / 测试）。 */
public final class InMemoryAsyncSlotStore implements AsyncSlotStore {

    private final AtomicReferenceArray<String> slots;

    public InMemoryAsyncSlotStore(int capacity) {
        this.slots = new AtomicReferenceArray<>(Math.max(1, capacity));
    }

    @Override
    public int tryAcquire(String owner, long ttlMs) {
        for (int i = 0; i < slots.length(); i++) {
            if (slots.compareAndSet(i, null, owner)) return i;
        }
        return -1;
    }

    @Override
    public void release(int slot, String owner) {
        if (slot >= 0 && slot < slots.length()) slots.compareAndSet(slot, owner, null);
    }

    @Override
    public boolean touch(int slot, String owner, long ttlMs) {
        return slot >= 0 && slot < slots.length() && owner.equals(slots.get(slot));
    }
}
