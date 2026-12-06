package com.jujin.agent.market.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/** 通用 OHLCV bar；settlement/openInterest 对期货有意义，FX/贵金属现货可为空。 */
public record Bar(
    LocalDate date,
    Instant openTime,
    Instant closeTime,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    BigDecimal close,
    BigDecimal settlement,
    long volume,
    BigDecimal amount,
    Long openInterest,
    String session,
    String source,
    Instant asOf
) {
    public Bar {
        date = Objects.requireNonNull(date, "date");
        open = Objects.requireNonNull(open, "open");
        high = Objects.requireNonNull(high, "high");
        low = Objects.requireNonNull(low, "low");
        close = Objects.requireNonNull(close, "close");
        amount = amount == null ? BigDecimal.ZERO : amount;
        session = session == null ? "ALL" : session;
        source = source == null ? "" : source;
    }
}
