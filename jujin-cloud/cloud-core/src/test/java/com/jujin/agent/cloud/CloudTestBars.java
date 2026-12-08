package com.jujin.agent.cloud;

import com.jujin.agent.storage.KLineBar;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Cloud 测试用 K 线构造器：不依赖 local 的 KlineStore 类型。 */
public final class CloudTestBars {

    private CloudTestBars() {}

    public static KLineBar bar(LocalDate date, BigDecimal open, BigDecimal high,
                               BigDecimal low, BigDecimal close, long volume,
                               BigDecimal amount) {
        return new Bar(date, open, high, low, close, volume, amount);
    }

    public static KLineBar bar(LocalDate date, String close) {
        var c = new BigDecimal(close);
        return bar(date, c, c, c, c, 100, new BigDecimal("1000"));
    }

    private record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                       BigDecimal close, long volume, BigDecimal amount) implements KLineBar {}
}
