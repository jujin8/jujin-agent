package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class AiguDiagnosisServiceTest {

    @Test
    void diagnoseLoadsBarsAndReturnsAssessment() {
        var port = new FakePort(bars(80, LocalDate.of(2026, 1, 1)));
        var service = new AiguDiagnosisService(port);
        var a = service.diagnose("600519", LocalDate.of(2026, 4, 30));
        assertNotNull(a);
        assertEquals(80, a.primitives().bars());
        assertEquals(AiguAssessment.Regime.NO_TRADE, a.regime());
    }

    @Test
    void emptyBarsIsNoTradeWithReason() {
        var service = new AiguDiagnosisService(new FakePort(List.of()));
        var a = service.diagnose("600519", LocalDate.of(2026, 4, 30));
        assertEquals(AiguAssessment.Regime.NO_TRADE, a.regime());
        assertTrue(a.reasons().get(0).contains("K 线"));
    }

    private static List<KLineBar> bars(int n, LocalDate start) {
        var out = new ArrayList<KLineBar>(n);
        for (int i = 0; i < n; i++) {
            var d = start.plusDays(i);
            out.add(new KlineStore.Bar(d,
                new BigDecimal("100"), new BigDecimal("101"),
                new BigDecimal("99"), new BigDecimal("100"),
                1000L, BigDecimal.ZERO));
        }
        return out;
    }

    private static final class FakePort implements KlineReadPort {
        private final List<KLineBar> bars;

        FakePort(List<KLineBar> bars) {
            this.bars = bars;
        }

        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) {
            return bars;
        }

        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) {
            return bars;
        }

        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) {
            return List.of();
        }

        @Override public Optional<LocalDate> latestDate(String code, Market market,
                                                        KlinePeriod period) {
            return bars.isEmpty() ? Optional.empty() : Optional.of(bars.get(bars.size() - 1).date());
        }

        @Override public Optional<LocalDate> earliestDate(String code, Market market,
                                                          KlinePeriod period) {
            return bars.isEmpty() ? Optional.empty() : Optional.of(bars.get(0).date());
        }

        @Override public long count(String code, Market market, KlinePeriod period) {
            return bars.size();
        }
    }
}
