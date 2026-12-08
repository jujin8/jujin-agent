package com.jujin.agent.local.market.client;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/** 成交额源抽象（供字段级组合与测试替身）。 */
public interface KLineAmountSource {
    Map<LocalDate, BigDecimal> fetchAmounts(String code, LocalDate start, LocalDate end)
            throws IOException, InterruptedException;
}
