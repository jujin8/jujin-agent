package com.jujin.agent.cloud;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CloudSectorRSTest {

    private static final LocalDate BASE = LocalDate.of(2026, 11, 1);
    private static final List<LocalDate> DATES = dates(20);

    @Test
    void acceleratingIndustryScoresAboveNeutral() {
        var service = new CloudSectorRS(new FakePerf(), new FakeClassification(),
            new FlatBenchmark());
        double hot = service.getStockRSAccel("600519", DATES.getLast());
        assertTrue(hot > 50 && hot <= 100, "强势行业应 >50，实际 " + hot);
        assertEquals(50.0, service.getStockRSAccel("300750", DATES.getLast()), 1e-9);
        assertEquals(50.0, service.getStockRSAccel("999999", DATES.getLast()), 1e-9);
    }

    @Test
    void missingHistoryReturnsNeutral() {
        var service = new CloudSectorRS(new EmptyPerf(),
            new FakeClassification(), new FlatBenchmark());
        assertEquals(50.0, service.getStockRSAccel("600519", DATES.getLast()), 1e-9);
    }

    private static List<LocalDate> dates(int n) {
        var out = new ArrayList<LocalDate>(n);
        for (int i = 0; i < n; i++) out.add(BASE.plusDays(i + 1));
        return List.copyOf(out);
    }

    private static final class EmptyPerf implements SectorPerfPort {
        @Override public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
            return Optional.empty();
        }
        @Override public Optional<History> history(LocalDate endOrNull, int maxDays) {
            return Optional.empty();
        }
    }

    private static final class FakePerf implements SectorPerfPort {
        @Override public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
            return Optional.empty();
        }

        @Override
        public Optional<History> history(LocalDate endOrNull, int maxDays) {
            var index = new HashMap<String, Integer>();
            index.put("600519", 0);
            index.put("300750", 1);
            double[][] returns = new double[DATES.size()][2];
            for (int d = 0; d < DATES.size(); d++) {
                // 行业 A 前 10 日微涨，后 10 日加速；行业 B 横盘。
                returns[d][0] = d < 10 ? 0.001 : 0.01;
                returns[d][1] = 0.0;
            }
            return Optional.of(new History(BASE, DATES, Map.copyOf(index), returns));
        }
    }

    private static final class FlatBenchmark implements KlineReadPort {
        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) { return List.of(); }
        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) { return List.of(); }
        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) {
            var out = new ArrayList<KLineBar>();
            out.add(new Bar(BASE, "4000"));
            for (LocalDate d : DATES) out.add(new Bar(d, "4000"));
            return out;
        }
        @Override public Optional<LocalDate> latestDate(String code, Market market,
                                                        KlinePeriod period) { return Optional.empty(); }
        @Override public Optional<LocalDate> earliestDate(String code, Market market,
                                                          KlinePeriod period) { return Optional.empty(); }
        @Override public long count(String code, Market market, KlinePeriod period) { return 0; }
    }

    private record Bar(LocalDate date, BigDecimal close) implements KLineBar {
        Bar(LocalDate date, String close) { this(date, new BigDecimal(close)); }
        @Override public BigDecimal open() { return close; }
        @Override public BigDecimal high() { return close; }
        @Override public BigDecimal low() { return close; }
        @Override public long volume() { return 100; }
    }

    private static final class FakeClassification implements StockClassificationPort {
        private static final Map<String, String> INDUSTRY = Map.of(
            "600519", "行业A", "300750", "行业B");

        @Override public boolean isEmpty() { return false; }
        @Override public int size() { return INDUSTRY.size(); }
        @Override public List<Sector> sectors(Kind kind) { return List.of(); }
        @Override public List<Sector> search(Kind kind, String query, int limit) {
            return List.of();
        }
        @Override public List<Member> match(Kind kind, String query) { return List.of(); }
        @Override public Set<String> codes(Kind kind, String query) { return Set.of(); }
        @Override public Optional<Member> of(String code) {
            var industry = INDUSTRY.get(code);
            return industry == null ? Optional.empty()
                : Optional.of(new Member(code, code, industry));
        }
    }
}
