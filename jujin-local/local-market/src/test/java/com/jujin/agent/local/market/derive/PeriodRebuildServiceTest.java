package com.jujin.agent.local.market.derive;

import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PeriodRebuildServiceTest {

    @TempDir
    Path dir;

    private static KLineBar bar(LocalDate d) {
        double v = 10 + d.getDayOfMonth() / 10.0;
        return new TencentFqKLineClient.TencentFqKLine(d,
            BigDecimal.valueOf(v), BigDecimal.valueOf(v + 1),
            BigDecimal.valueOf(v - 1), BigDecimal.valueOf(v), 100);
    }

    @Test
    void derivesWeeklyAndMonthlyFromRawDaily() {
        var store = new KlineStore(dir);
        var daily = new ArrayList<KLineBar>();
        for (LocalDate d = LocalDate.of(2024, 1, 2); !d.isAfter(LocalDate.of(2024, 3, 29));
             d = d.plusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY
                && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                daily.add(bar(d));
            }
        }
        store.upsert(daily, "600519", com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY);

        var service = new PeriodRebuildService(store, new MarketBarIngestor(store));
        int written = service.rebuildOne("600519", LocalDate.of(2024, 1, 1),
            LocalDate.of(2024, 3, 31));

        assertTrue(written > 0);
        assertFalse(store.queryRaw("600519", com.jujin.agent.storage.Market.CN,
            KlinePeriod.WEEKLY, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 3, 31)).isEmpty());
        assertFalse(store.queryRaw("600519", com.jujin.agent.storage.Market.CN,
            KlinePeriod.MONTHLY, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 3, 31)).isEmpty());
    }

    @Test
    void noDailyDataIsNoOp() {
        var store = new KlineStore(dir);
        assertEquals(0, new PeriodRebuildService(store, new MarketBarIngestor(store))
            .rebuildOne("600000", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 3, 31)));
    }
}
