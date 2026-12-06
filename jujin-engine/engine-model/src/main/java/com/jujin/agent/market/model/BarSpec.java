package com.jujin.agent.market.model;

import java.util.Objects;

/**
 * K 线口径。{@link #seriesKey()} 是缓存键和存储序列的唯一口径标识。
 */
public record BarSpec(
    BarPeriod period,
    AdjustmentType adjustmentType,
    RollSpec rollSpec,
    String session,
    PriceType priceType
) {

    public BarSpec {
        period = Objects.requireNonNull(period, "period");
        adjustmentType = Objects.requireNonNull(adjustmentType, "adjustmentType");
        rollSpec = rollSpec == null ? RollSpec.none() : rollSpec;
        session = session == null || session.isBlank() ? "ALL" : session.strip().toUpperCase();
        priceType = priceType == null ? PriceType.CLOSE : priceType;
        if ((adjustmentType == AdjustmentType.FUTURES_BACK
            || adjustmentType == AdjustmentType.FUTURES_RATIO)
            && rollSpec.rule() == RollRule.NONE) {
            throw new IllegalArgumentException("连续期货复权必须提供 RollSpec");
        }
    }

    public static BarSpec dailyClose() {
        return new BarSpec(BarPeriod.DAY_1, AdjustmentType.NONE, RollSpec.none(),
            "ALL", PriceType.CLOSE);
    }

    public String seriesKey() {
        return period.name() + "|" + adjustmentType.name() + "|" + rollSpec.key()
            + "|" + session + "|" + priceType.name();
    }
}
