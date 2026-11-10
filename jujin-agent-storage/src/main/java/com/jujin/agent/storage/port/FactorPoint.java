package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

    /** 因子变化点：date 起该因子生效（含当日）。 */
public record FactorPoint(LocalDate date, double factor) {}
