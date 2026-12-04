package com.jujin.agent.storage.port;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;

import java.util.List;

/**
 * K 线写入端口 —— 采集/回填只负责归一化后的 bar，具体落 SQLite 还是 cloud
 * staging/active ingest 由运行形态决定。
 */
public interface KlineWritePort {

    /** 写入个股某周期 K 线，返回合并后该行集总条数。 */
    int upsert(List<? extends KLineBar> bars, String code, Market market, KlinePeriod period);

    /** 写入指数某周期 K 线，返回合并后指数行集总条数。 */
    int upsertIndex(List<? extends KLineBar> bars, String code, Market market, KlinePeriod period);
}
