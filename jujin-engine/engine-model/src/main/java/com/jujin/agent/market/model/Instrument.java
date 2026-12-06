package com.jujin.agent.market.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 标的元数据。行情序列与标的身份分离，历史行情不随元数据修改而丢失。 */
public record Instrument(
    InstrumentId id,
    InstrumentKind kind,
    String name,
    String currency,
    String unit,
    BigDecimal tickSize,
    BigDecimal lotSize,
    BigDecimal multiplier,
    LocalDate firstTradeDate,
    LocalDate lastTradeDate,
    SettlementType settlementType,
    String calendarId,
    List<TradingSession> sessions,
    InstrumentStatus status,
    Map<String, String> attributes
) {

    public enum SettlementType {
        CASH,
        PHYSICAL,
        NONE
    }

    public Instrument {
        id = Objects.requireNonNull(id, "id");
        kind = Objects.requireNonNull(kind, "kind");
        name = Objects.requireNonNull(name, "name").strip();
        currency = Objects.requireNonNull(currency, "currency").strip().toUpperCase();
        unit = Objects.requireNonNull(unit, "unit").strip().toUpperCase();
        settlementType = settlementType == null ? SettlementType.NONE : settlementType;
        status = status == null ? InstrumentStatus.ACTIVE : status;
        calendarId = Objects.requireNonNull(calendarId, "calendarId").strip();
        sessions = sessions == null ? List.of() : List.copyOf(sessions);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("currency 必须是 ISO 4217 三位代码: " + currency);
        }
        if (calendarId.isBlank()) {
            throw new IllegalArgumentException("calendarId 不能为空");
        }
    }
}
