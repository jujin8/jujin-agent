package com.jujin.agent.market.client;

import com.jujin.agent.market.client.ValuationClient;

import java.util.List;

/** 估值日频采集写入端口。 */
public interface ValuationWritePort {
    void append(String code, List<ValuationClient.Valuation> rows);
}
