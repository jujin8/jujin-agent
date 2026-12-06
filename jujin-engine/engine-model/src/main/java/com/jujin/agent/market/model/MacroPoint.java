package com.jujin.agent.market.model;

import java.time.Instant;
import java.time.LocalDate;

/** 一个宏观/经济序列观测点；releaseAt 用于点时可复现。 */
public record MacroPoint(
    String seriesId,
    LocalDate asOf,
    String period,
    Double value,
    Instant releaseAt,
    Instant revisedAt,
    String source
) {
    public MacroPoint {
        if (seriesId == null || seriesId.isBlank()) {
            throw new IllegalArgumentException("seriesId 不能为空");
        }
        if (asOf == null) throw new IllegalArgumentException("asOf 不能为空");
        period = period == null ? "" : period;
        source = source == null ? "" : source;
    }
}
