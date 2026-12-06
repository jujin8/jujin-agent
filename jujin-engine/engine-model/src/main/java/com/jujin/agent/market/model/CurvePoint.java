package com.jujin.agent.market.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;

/** 期限结构/远期曲线上的一个点。 */
public record CurvePoint(
    InstrumentId underlying,
    LocalDate asOf,
    InstrumentId contract,
    Integer tenorDays,
    BigDecimal price,
    BigDecimal settlement,
    String source
) {
    public CurvePoint {
        underlying = Objects.requireNonNull(underlying, "underlying");
        asOf = Objects.requireNonNull(asOf, "asOf");
        contract = Objects.requireNonNull(contract, "contract");
        price = Objects.requireNonNull(price, "price");
        source = source == null ? "" : source;
    }
}
