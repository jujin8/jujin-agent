package com.jujin.agent.market.collect;

import com.jujin.agent.market.port.EventBackfillPort;

/** Process-local default for embedded/cloud hosts without a checkpoint adapter. */
public final class InMemoryEventBackfillStateStore implements EventBackfillStateStore {

    private volatile EventBackfillPort.Progress progress;
    private volatile int cursor;

    @Override public EventBackfillPort.Progress load() { return progress; }
    @Override public void save(EventBackfillPort.Progress progress) { this.progress = progress; }
    @Override public int readNewsCursor(int size) { return size <= 0 ? 0 : Math.floorMod(cursor, size); }
    @Override public void writeNewsCursor(int cursor) { this.cursor = cursor; }
}
