package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

    /** 市场上下文行。 */
public record MarketContextRow(
            LocalDate asOf,
            double timingScore,
            double drawdown60d,
            int trendRegime,
            double benchmarkChange,
            Map<String, Double> sectorHeat) {}
