package com.jujin.agent.local.market.client;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.client.TencentFqKLineClient;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

@Tag("network")
class TencentFqKLineClientTest {

    private final TencentFqKLineClient client = new TencentFqKLineClient();

    @Test
    void fetchesAdjForwardKLineAcrossExDividendDate() throws Exception {
        var bars = client.fetch("600188", Market.CN,
            LocalDate.of(2023, 4, 25), LocalDate.of(2023, 5, 15));
        assertNotNull(bars);
        assertFalse(bars.isEmpty(), "should have bars");
        // 兖矿能源 2023-05-05 除权（10送10），前复权下应无跳空缺口
        double maxGap = 0;
        for (int i = 1; i < bars.size(); i++) {
            double prevClose = bars.get(i - 1).close().doubleValue();
            double curOpen = bars.get(i).open().doubleValue();
            maxGap = Math.max(maxGap, Math.abs(curOpen / prevClose - 1));
        }
        System.out.println("bars=" + bars.size() + " maxGap=" + maxGap
            + " first=" + bars.getFirst().date() + "@" + bars.getFirst().close()
            + " last=" + bars.getLast().date() + "@" + bars.getLast().close());
        assertTrue(maxGap < 0.15, "前复权不应有 >15% 跳空缺口, actual=" + maxGap);
    }

    @Test
    void fetchesMultiYearHistoryByPaging() throws Exception {
        var bars = client.fetch("300856", Market.CN,
            LocalDate.of(2022, 10, 1), LocalDate.of(2026, 8, 20));
        assertNotNull(bars);
        assertTrue(bars.size() > 800, "多页拉取应覆盖 2022-10 至今, got " + bars.size());
        System.out.println("total bars=" + bars.size()
            + " first=" + bars.getFirst().date() + " last=" + bars.getLast().date());
        assertEquals(LocalDate.of(2022, 10, 1).isAfter(bars.getFirst().date()), false,
            "应覆盖到 start 附近");
        assertTrue(bars.getLast().date().isAfter(LocalDate.of(2026, 8, 1)),
            "应包含最近交易日");
    }
}
