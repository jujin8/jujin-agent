package com.jujin.agent.storage.port;

import com.jujin.agent.storage.MarketTime;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 一致预期（分析师预测）读取端口 —— 以东财"采集日"为粒度的历史快照。 */
public interface ConsensusPort {

    /** 截至 asOf 的一致预期快照（采集日升序）。 */
    List<Snapshot> querySnapshots(String code, LocalDate asOf);

    default Optional<LocalDate> latestDate(String code) {
        return querySnapshots(code, MarketTime.today()).stream()
            .map(Snapshot::date).max(java.util.Comparator.naturalOrder());
    }
}
