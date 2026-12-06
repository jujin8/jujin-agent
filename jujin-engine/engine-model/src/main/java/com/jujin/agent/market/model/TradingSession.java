package com.jujin.agent.market.model;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 一个交易时段。
 *
 * <p>overnight 用于夜盘：close 可能早于 open（例如 21:00 → 02:30）。
 */
public record TradingSession(
    ZoneId zone,
    LocalTime open,
    LocalTime close,
    boolean overnight,
    String label
) {
    public TradingSession {
        zone = Objects.requireNonNull(zone, "zone");
        open = Objects.requireNonNull(open, "open");
        close = Objects.requireNonNull(close, "close");
        label = label == null ? "" : label.strip();
        if (!overnight && !close.isAfter(open)) {
            throw new IllegalArgumentException("非夜盘 session 的 close 必须晚于 open");
        }
    }
}
