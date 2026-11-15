package com.jujin.agent.quant.strategy;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.jujin.agent.quant.contract.StockScore;

/**
 * 艾古选股清单组装（{@link AiguSelectionService.assemble}）。
 *
 * <p>钉的是"名单语义"：selected 只收形态全过的、rejected 必须逐条给出被拦下的条件、
 * {@code passed} 统计的是<b>通过总数</b>（不是清单长度）、两侧都受 limit 约束。
 */
class AiguSelectionServiceTest {

    private static final LocalDate D = LocalDate.of(2026, 10, 20);

    private static StockScore score(String code, double aigu, double counter, double bear,
                                    double roadmap, double fundamental) {
        return new StockScore(code, "名称" + code, "行业",
            60, fundamental, 50, 50, 50, 50, 50, aigu, 50, roadmap, bear, counter, 20, 0, 0, 0, 0);
    }

    private static AiguSelectionService.GateContext gate(double g) {
        return new AiguSelectionService.GateContext(D, g > 50, g, D, 45.0, 0.03);
    }

    @Test
    void selectedTakesOnlyPatternPassers_rejectedExplainsTheRest() {
        var scores = List.of(
            score("A", 60, 55, 20, 40, 70),   // 全过
            score("B", 58, 30, 20, 40, 70),   // 缺多头逆击
            score("C", 55, 55, 20, 40, 70));  // 全过

        var sel = AiguSelectionService.assemble(D, scores, 10, gate(50));

        assertEquals(3, sel.considered());
        assertEquals(2, sel.passed(), "passed 统计通过总数，与清单长度无关");
        assertEquals(List.of("A", "C"),
            sel.selected().stream().map(e -> e.score().code()).toList());
        assertEquals(List.of("B"), sel.rejected().stream().map(e -> e.score().code()).toList());
        assertEquals(List.of("多头逆击"), sel.rejected().get(0).failed());
    }

    @Test
    void limitCapsBothLists_butPassedCountsAll() {
        var scores = List.of(
            score("A", 60, 55, 20, 40, 70),
            score("B", 59, 55, 20, 40, 70),
            score("C", 58, 55, 20, 40, 70),
            score("D", 57, 10, 20, 40, 70),
            score("E", 56, 10, 20, 40, 70),
            score("F", 55, 10, 20, 40, 70));

        var sel = AiguSelectionService.assemble(D, scores, 2, gate(50));

        assertEquals(2, sel.selected().size(), "selected 受 limit 约束");
        assertEquals(2, sel.rejected().size(), "rejected 受 limit 约束");
        assertEquals(3, sel.passed(), "passed 统计全部通过者（含被 limit 截断的）");
        assertEquals(List.of("A", "B"), sel.selected().stream().map(e -> e.score().code()).toList());
    }

    @Test
    void rejectedKeepsScoreOrder_soTopFailuresSurfaceFirst() {
        var scores = List.of(
            score("HIGH", 65, 10, 20, 40, 70),
            score("MID", 62, 10, 20, 40, 70),
            score("LOW", 51, 10, 20, 40, 70));

        var sel = AiguSelectionService.assemble(D, scores, 2, gate(50));

        assertEquals(List.of("HIGH", "MID"),
            sel.rejected().stream().map(e -> e.score().code()).toList());
    }

    @Test
    void weakZoneGate_appliesToSelection() {
        // 同一候选：常态门槛进 selected，弱势区门槛被拦下并点名"综合分"
        var scores = List.of(score("A", 52, 55, 20, 40, 70));

        var normal = AiguSelectionService.assemble(D, scores, 10, gate(50));
        assertEquals(1, normal.selected().size());

        var weak = AiguSelectionService.assemble(D, scores, 10, gate(55));
        assertEquals(0, weak.selected().size());
        assertEquals(0, weak.passed(), "弱势区门槛下不通过");
        assertTrue(weak.rejected().get(0).failed().contains("综合分"));
    }
}
