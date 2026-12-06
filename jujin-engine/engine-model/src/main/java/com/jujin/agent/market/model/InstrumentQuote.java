package com.jujin.agent.market.model;

import java.math.BigDecimal;
import java.time.Instant;

/** 通用报价；不携带 PE/PB/市值等股票专属字段。 */
public record InstrumentQuote(
    InstrumentId id,
    BigDecimal bid,
    BigDecimal ask,
    BigDecimal last,
    BigDecimal previousClose,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    Long volume,
    Long openInterest,
    String currency,
    Instant timestamp,
    String source,
    boolean delayed
) {}
