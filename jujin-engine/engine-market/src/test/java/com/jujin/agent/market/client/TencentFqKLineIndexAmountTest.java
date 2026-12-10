package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 指数 K 线没有真实成交额：不能用“指数点位 × 成交量”伪造成交额。 */
class TencentFqKLineIndexAmountTest {

    private static TencentFqKLineClient.TencentFqKLine bar(boolean index) {
        return new TencentFqKLineClient.TencentFqKLine(
            LocalDate.of(2026, 12, 9),
            BigDecimal.valueOf(3630), BigDecimal.valueOf(3644),
            BigDecimal.valueOf(3613), BigDecimal.valueOf(3635),
            434_697_901L, index);
    }

    @Test
    void indexAmountIsUnavailable() {
        assertEquals(0, BigDecimal.ZERO.compareTo(bar(true).amount()));
    }

    @Test
    void indexVolumeIsConvertedFromSharesToLots() {
        assertEquals(4_346_979L, bar(true).volume(),
            "指数源 volume 是股，本地 bars 约定手，须 ÷100");
    }

    @Test
    void stockAmountStillEstimated() {
        assertTrue(bar(false).amount().signum() > 0);
        assertEquals(434_697_901L, bar(false).volume(), "个股 volume 已是手，不能改");
    }
}
