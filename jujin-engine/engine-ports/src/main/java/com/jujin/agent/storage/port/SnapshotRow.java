package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

    /** 单只股票单日快照（含回测成交所需的全部字段）。 */
public record SnapshotRow(
        String code,
        LocalDate asOf,
        boolean isSt,
        boolean tradeable,
        boolean liquid,
        double closePrice,
        double openPrice,
        double highPrice,
        double lowPrice,
        long volume,
        double amount) {}
