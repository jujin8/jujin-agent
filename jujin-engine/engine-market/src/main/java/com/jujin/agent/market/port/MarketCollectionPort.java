package com.jujin.agent.market.port;

/** 调度任务所需的行情采集编排能力。 */
public interface MarketCollectionPort {
    int indexes();
    int staleKlines();
    int driftedRecollect();
    int fullRecollect();
    int consensusStale(int days);
    int sectors();
    int margin();
    int valuation();
}
