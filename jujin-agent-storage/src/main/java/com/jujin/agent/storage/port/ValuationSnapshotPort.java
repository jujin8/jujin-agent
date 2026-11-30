package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

/**
 * 某日全市场估值快照（PE/PB/PS/PCF/总市值）—— 行业估值分位与个股估值的横截面来源。
 *
 * <p>与 {@link ValuationPort} 的分工：后者给单只股票的历史序列（算分位），
 * 本端口给某一天的全市场横截面（算行业中位数/对比），一次查询替代逐股点查。
 */
public interface ValuationSnapshotPort {

    /** 某日全市场估值；date 是实际使用的数据日期。 */
    record Snapshot(LocalDate date, Map<String, ValuationRecord> byCode) {}

    Optional<Snapshot> valuation(LocalDate dateOrNull);
}
