package com.jujin.agent.quant;

import com.jujin.agent.storage.KLineBar;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 测试用 KLineBar 构造，避免依赖 local-storage 的 KlineStore.Bar。 */
public final class TestBars {
    private TestBars() {}

    public static KLineBar bar(LocalDate date, BigDecimal open, BigDecimal high,
                               BigDecimal low, BigDecimal close, long volume, double amount) {
        return bar(date, open.doubleValue(), high.doubleValue(), low.doubleValue(),
            close.doubleValue(), volume, amount);
    }

    public static KLineBar bar(LocalDate date, double open, double high, double low,
                               double close, long volume, double amount) {
        return new KLineBar() {
            public LocalDate date() { return date; }
            public BigDecimal open() { return BigDecimal.valueOf(open); }
            public BigDecimal high() { return BigDecimal.valueOf(high); }
            public BigDecimal low() { return BigDecimal.valueOf(low); }
            public BigDecimal close() { return BigDecimal.valueOf(close); }
            public long volume() { return volume; }
            public BigDecimal amount() { return BigDecimal.valueOf(amount); }
        };
    }
}
