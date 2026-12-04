package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;

/** 一致预期采集写入端口。 */
public interface ConsensusWritePort {
    void append(String code, LocalDate fetchDate, List<ConsensusRecord> records);
}
