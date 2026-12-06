package com.jujin.agent.market.port;

import com.jujin.agent.storage.port.ValuationRecord;

import java.util.List;

/** 估值日频采集写入端口。 */
public interface ValuationWritePort {
    void append(String code, List<ValuationRecord> rows);
}
