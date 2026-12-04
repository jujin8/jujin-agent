package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

    /** 因子行 — 用于批量写入。 */
public record FactorRow(String code, LocalDate asOf,
                             Map<String, Double> factors, int availableCount) {}
