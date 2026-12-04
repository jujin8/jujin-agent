package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.SectorEntry;

import java.time.LocalDate;
import java.util.List;

/** 板块快照采集写入端口。 */
public interface SectorWritePort {
    void append(String source, String type, LocalDate date, List<SectorEntry> sectors);
}
