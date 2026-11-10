package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;

/** 一致预期（分析师预测）读取端口 —— 以东财"采集日"为粒度的历史快照。 */
public interface ConsensusPort {

    /** 截至 asOf 的一致预期快照（采集日升序）。 */
    List<Snapshot> querySnapshots(String code, LocalDate asOf);
}
