package com.jujin.agent.market.client;

import com.jujin.agent.market.client.MarginClient;

import java.util.List;

/** 融资融券采集写入端口。 */
public interface MarginWritePort {
    void append(String code, List<MarginClient.MarginData> rows);
}
