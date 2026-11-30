package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.factor.AiguAction;
import com.jujin.agent.quant.factor.AiguChannel;
import com.jujin.agent.quant.factor.AiguDecision;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规则优先选股：不再按 aiguScore 预筛；排序 R5 > R2 > R4 > R3 > R6 > R7；
 * R1/否决进 rejected，R8 只观察，NONE 不刷屏。
 */
class AiguSelectionServiceTest {

    private static final LocalDate D = LocalDate.of(2026, 10, 20);

    private static StockScore score(String code, double aigu) {
        return new StockScore(code, "名称" + code, "行业",
            60, 70, 50, 50, 50, 50, 50, aigu, 50, 40, 20, 55, 20, 0, 0, 0, 0);
    }

    private static StockIdentity id(String code) {
        return StockIdentity.of(code, "名称" + code, Market.CN);
    }

    private static AiguDecision buy(AiguChannel channel, double strength) {
        return new AiguDecision(AiguAction.BUY, channel, strength, "买点",
            List.of("结构失效"), false, 9.5);
    }

    private static AiguDecision avoidR1() {
        return new AiguDecision(AiguAction.AVOID, AiguChannel.R1, 80,
            "震荡放量滞涨；已有仓应平仓，向上突破反是卖点",
            List.of("放量突破上沿"), true, Double.NaN);
    }

    private static AiguDecision watchR8() {
        return new AiguDecision(AiguAction.WATCH, AiguChannel.R8, 55,
            "缩量下跌，等待逆击", List.of("继续放量下跌"), false, Double.NaN);
    }

    private static AiguDecision none() {
        return new AiguDecision(AiguAction.NONE, AiguChannel.NONE, 0,
            "无清晰艾古结构，空仓等待", List.of("出现清晰结构"), false, Double.NaN);
    }

    private static AiguSelectionService.Candidate c(String code, double aigu, AiguDecision d) {
        return new AiguSelectionService.Candidate(id(code), score(code, aigu), d);
    }

    private static AiguSelectionService.GateContext gate(double g) {
        return new AiguSelectionService.GateContext(D, g > 50, g, D, 45.0, 0.03);
    }

    @Test
    void lowScoreR2IsSelected() {
        var sel = AiguSelectionService.assemble(D,
            List.of(c("LOW", 10, buy(AiguChannel.R2, 80))), 10, gate(50), 0);
        assertEquals(List.of("LOW"), sel.selected().stream().map(e -> e.code()).toList());
        assertEquals(1, sel.passed());
    }

    @Test
    void channelPriorityR5ThenR2ThenR4ThenR3ThenR6ThenR7() {
        var sel = AiguSelectionService.assemble(D, List.of(
            c("R7", 90, buy(AiguChannel.R7, 90)),
            c("R6", 90, buy(AiguChannel.R6, 90)),
            c("R3", 90, buy(AiguChannel.R3, 90)),
            c("R4", 90, buy(AiguChannel.R4, 90)),
            c("R2", 90, buy(AiguChannel.R2, 90)),
            c("R5", 90, buy(AiguChannel.R5, 90))), 10, gate(50), 0);
        assertEquals(List.of("R5", "R2", "R4", "R3", "R6", "R7"),
            sel.selected().stream().map(e -> e.code()).toList());
    }

    @Test
    void strengthThenScoreBreaksTies() {
        var sel = AiguSelectionService.assemble(D, List.of(
            c("S70", 90, buy(AiguChannel.R2, 70)),
            c("S80", 50, buy(AiguChannel.R2, 80)),
            c("S80H", 95, buy(AiguChannel.R2, 80))), 10, gate(50), 0);
        assertEquals(List.of("S80H", "S80", "S70"),
            sel.selected().stream().map(e -> e.code()).toList());
    }

    @Test
    void r1GoesToRejectedWithExitFlag() {
        var sel = AiguSelectionService.assemble(D,
            List.of(c("RISK", 90, avoidR1())), 10, gate(50), 0);
        assertTrue(sel.selected().isEmpty());
        assertEquals(List.of("RISK"), sel.rejected().stream().map(e -> e.code()).toList());
        assertTrue(sel.rejected().get(0).decision().exitExisting());
        assertTrue(sel.rejected().get(0).failed().get(0).contains("平仓"));
        assertEquals(1, sel.avoided());
    }

    @Test
    void r8IsWatchNotSelected() {
        var sel = AiguSelectionService.assemble(D,
            List.of(c("WATCH", 90, watchR8())), 10, gate(50), 0);
        assertTrue(sel.selected().isEmpty());
        assertEquals(List.of("WATCH"), sel.rejected().stream().map(e -> e.code()).toList());
        assertEquals(1, sel.watching());
    }

    @Test
    void noneIsCountedButNotListed() {
        var sel = AiguSelectionService.assemble(D,
            List.of(c("NONE", 90, none())), 10, gate(50), 0);
        assertTrue(sel.selected().isEmpty());
        assertTrue(sel.rejected().isEmpty());
        assertEquals(1, sel.considered());
        assertEquals(0, sel.passed());
    }

    @Test
    void limitCapsListsButPassedCountsAll() {
        var sel = AiguSelectionService.assemble(D, List.of(
            c("A", 60, buy(AiguChannel.R2, 90)),
            c("B", 60, buy(AiguChannel.R2, 80)),
            c("C", 60, buy(AiguChannel.R2, 70))), 2, gate(50), 0);
        assertEquals(2, sel.selected().size());
        assertEquals(3, sel.passed());
    }

    @Test
    void missingScoreStillEligibleAndFallsBackToZero() {
        var candidate = new AiguSelectionService.Candidate(id("MISS"), null,
            buy(AiguChannel.R2, 80));
        var sel = AiguSelectionService.assemble(D, List.of(candidate), 10, gate(50), 0);
        assertEquals(List.of("MISS"), sel.selected().stream().map(e -> e.code()).toList());
        assertNotNull(sel.selected().get(0).score());
        assertEquals(0.0, sel.selected().get(0).score().aiguScore(), 1e-9);
    }

    @Test
    void weakZoneGateDoesNotFilterRuleBuy() {
        var sel = AiguSelectionService.assemble(D,
            List.of(c("LOW", 10, buy(AiguChannel.R2, 80))), 10, gate(55), 0);
        assertEquals(List.of("LOW"), sel.selected().stream().map(e -> e.code()).toList());
    }

    @Test
    void dataSkippedIsCountedInConsidered() {
        var sel = AiguSelectionService.assemble(D, List.of(), 10, gate(50), 3);
        assertEquals(3, sel.considered());
        assertEquals(3, sel.dataSkipped());
    }

    @Test
    void rejectedOrdersR1BeforeWatch() {
        var sel = AiguSelectionService.assemble(D, List.of(
            c("WATCH", 90, watchR8()),
            c("RISK", 10, avoidR1())), 10, gate(50), 0);
        assertEquals(List.of("RISK", "WATCH"),
            sel.rejected().stream().map(e -> e.code()).toList());
    }

    @Test
    void scanFindsShortIpoR6() {
        var bars = ipoBars(D.minusDays(12));
        var service = new AiguSelectionService(new FakePort(bars));
        var scan = service.scanCandidates(D,
            List.of(StockIdentity.of("688001", "新股", Market.CN)), Map.of());
        assertEquals(1, scan.candidates().size());
        assertEquals(AiguAction.BUY, scan.candidates().get(0).decision().action());
        assertEquals(AiguChannel.R6, scan.candidates().get(0).decision().channel());
    }

    @Test
    void scanSkipsOldStockWithTooFewBars() {
        var bars = flatBars(40, D.minusDays(800));
        var service = new AiguSelectionService(new FakePort(bars));
        var scan = service.scanCandidates(D,
            List.of(StockIdentity.of("600000", "老股", Market.CN)), Map.of());
        assertTrue(scan.candidates().isEmpty());
        assertEquals(1, scan.dataSkipped());
    }

    @Test
    void scanSkipsStStock() {
        var bars = ipoBars(D.minusDays(12));
        var service = new AiguSelectionService(new FakePort(bars));
        var scan = service.scanCandidates(D,
            List.of(StockIdentity.of("688001", "*ST新股", Market.CN)), Map.of());
        assertTrue(scan.candidates().isEmpty());
        assertEquals(0, scan.dataSkipped());
    }

    // ── helpers ────────────────────────────────────────────────

    private static List<KLineBar> ipoBars(LocalDate start) {
        int n = 10;
        double[] o = fill(n, 100), h = fill(n, 101), l = fill(n, 99),
            c = fill(n, 100), v = fill(n, 1000);
        o[0] = 105; c[0] = 98; h[0] = 106; l[0] = 97;
        o[1] = 98; c[1] = 106; h[1] = 107; l[1] = 97; v[1] = 3000;
        return toBars(o, h, l, c, v, start);
    }

    private static List<KLineBar> flatBars(int n, LocalDate start) {
        return toBars(fill(n, 100), fill(n, 101), fill(n, 99),
            fill(n, 100), fill(n, 1000), start);
    }

    private static double[] fill(int n, double v) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, v);
        return a;
    }

    private static List<KLineBar> toBars(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, LocalDate start) {
        var out = new ArrayList<KLineBar>(open.length);
        for (int i = 0; i < open.length; i++) {
            out.add(new KlineStore.Bar(start.plusDays(i),
                BigDecimal.valueOf(open[i]), BigDecimal.valueOf(high[i]),
                BigDecimal.valueOf(low[i]), BigDecimal.valueOf(close[i]),
                (long) volume[i], BigDecimal.valueOf(1000)));
        }
        return out;
    }

    private static final class FakePort implements KlineReadPort {
        private final List<KLineBar> bars;

        FakePort(List<KLineBar> bars) { this.bars = bars; }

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
            return bars.isEmpty() ? Optional.empty()
                : Optional.of(bars.get(bars.size() - 1).date());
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
