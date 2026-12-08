package com.jujin.agent.market.collect;

import com.jujin.agent.market.port.EventBackfillPort;

/** Durable/checkpoint state for event backfill progress and the news cursor. */
public interface EventBackfillStateStore {

    EventBackfillPort.Progress load();

    void save(EventBackfillPort.Progress progress);

    int readNewsCursor(int size);

    void writeNewsCursor(int cursor);
}
