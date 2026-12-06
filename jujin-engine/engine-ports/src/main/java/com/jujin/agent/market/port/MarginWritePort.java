package com.jujin.agent.market.port;

import com.jujin.agent.storage.port.MarginRecord;

import java.util.List;

/** 融资融券采集写入端口。 */
public interface MarginWritePort {
    void append(String code, List<MarginRecord> rows);
}
