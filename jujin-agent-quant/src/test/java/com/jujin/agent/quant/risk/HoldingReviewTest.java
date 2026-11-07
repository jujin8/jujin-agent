package com.jujin.agent.quant.risk;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 持仓体检的判定规则 —— 这里钉的是"什么算矛盾"。
 *
 * <p>每条规则都对应一个真实场景：重仓看空、重仓没把握、轻仓看好、配置与结论不符、
 * 全是 HOLD、高现金空等。规则错了不会报错，只会给出**看起来很有洞察力的错误建议**。
 */
class HoldingReviewTest {

    private static HoldingReview.Holding h(String code, double weight, String decision,
                                          Double confidence, Double suggestedPct) {
        return new HoldingReview.Holding(code, "名称" + code, weight, decision, confidence, suggestedPct);
    }

    /** 最该处理的一类：重仓 + 看空。 */
    @Test
    void heavyWeightBearish_isHighSeverity() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.35, "SELL", 80.0, 0.0)), 0.2);

        var high = f.stream().filter(x -> x.severity() == HoldingReview.Severity.HIGH).toList();
        assertEquals(1, high.size(), f.toString());
        assertTrue(high.get(0).what().contains("35.0%"));
        assertTrue(high.get(0).what().contains("SELL"));
        assertTrue(high.get(0).why().contains("为什么还拿着"), "要说清问题性质: " + high.get(0).why());
    }

    @Test
    void underweightDecision_alsoCountsAsBearish() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.25, "UNDERWEIGHT", 70.0, null)), 0);
        assertTrue(f.stream().anyMatch(x -> x.severity() == HoldingReview.Severity.HIGH), f.toString());
    }

    /** 重仓但没把握 → MEDIUM（不是 HIGH：它不矛盾，只是弱）。 */
    @Test
    void heavyWeightLowConfidence_isMedium() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.30, "HOLD", 45.0, null)), 0);

        assertTrue(f.stream().noneMatch(x -> x.severity() == HoldingReview.Severity.HIGH),
            "不该报 HIGH: " + f);
        var m = f.stream().filter(x -> x.severity() == HoldingReview.Severity.MEDIUM).toList();
        assertEquals(1, m.size());
        assertTrue(m.get(0).what().contains("45"));
    }

    /** 轻仓看好 → INFO（可能是机会，也可能是主动试探；不该升级成警报）。 */
    @Test
    void lightWeightBullish_isInfoOnly() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.03, "BUY", 85.0, null)), 0.5);

        var info = f.stream().filter(x -> x.severity() == HoldingReview.Severity.INFO).toList();
        assertTrue(info.stream().anyMatch(x -> x.what().contains("仅占")), f.toString());
        assertTrue(f.stream().noneMatch(x -> x.severity() == HoldingReview.Severity.HIGH));
    }

    /** 配置与自己的结论不一致 —— 这是体检最独有的一条。 */
    @Test
    void suggestionGap_isFlaggedWithDirection() {
        var heavier = HoldingReview.evaluate(List.of(h("A", 0.10, "BUY", 80.0, 40.0)), 0);
        var up = heavier.stream().filter(x -> x.what().contains("建议 40%")).findFirst();
        assertTrue(up.isPresent(), heavier.toString());
        assertTrue(up.get().todo().contains("该更重"), "差额为正要说「没加」: " + up.get().todo());

        var lighter = HoldingReview.evaluate(List.of(h("B", 0.45, "HOLD", 70.0, 10.0)), 0);
        var down = lighter.stream().filter(x -> x.what().contains("建议 10%")).findFirst();
        assertTrue(down.isPresent(), lighter.toString());
        assertTrue(down.get().todo().contains("该更轻"), down.get().todo());
    }

    /** 差距小于阈值不报（避免噪声）。 */
    @Test
    void smallSuggestionGap_isSilent() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.20, "BUY", 80.0, 25.0)), 0);
        assertTrue(f.stream().noneMatch(x -> x.what().contains("诊断建议")), "10 个百分点差距不该报: " + f);
    }

    /** 全是 HOLD → 组合缺乏主张。 */
    @Test
    void allHold_suggestsLackOfConviction() {
        var f = HoldingReview.evaluate(List.of(
            h("A", 0.2, "HOLD", 60.0, null),
            h("B", 0.2, "HOLD", 55.0, null),
            h("C", 0.2, "HOLD", 50.0, null)), 0.4);

        assertTrue(f.stream().anyMatch(x -> x.what().contains("都是 HOLD")), f.toString());
    }

    /** 两只 HOLD 不触发（样本太小，说"缺乏主张"不公平）。 */
    @Test
    void twoHoldingsAllHold_noFinding() {
        var f = HoldingReview.evaluate(List.of(
            h("A", 0.3, "HOLD", 60.0, null), h("B", 0.3, "HOLD", 60.0, null)), 0.4);
        assertTrue(f.stream().noneMatch(x -> x.what().contains("都是 HOLD")), f.toString());
    }

    /** 高现金 + 无看多 → 在等什么。 */
    @Test
    void highCashNoBullish_isFlagged() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.1, "HOLD", 60.0, null)), 0.7);
        assertTrue(f.stream().anyMatch(x -> x.what().contains("现金占")), f.toString());
    }

    @Test
    void highCashWithBullish_isNotFlagged() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.1, "BUY", 80.0, null)), 0.7);
        assertTrue(f.stream().noneMatch(x -> x.what().contains("现金占")), f.toString());
    }

    @Test
    void emptyHoldings_isExplicit() {
        var f = HoldingReview.evaluate(List.of(), 1.0);
        assertEquals(1, f.size());
        assertTrue(f.get(0).what().contains("没有持仓"));
    }

    // ── 摘要与排序 ──────────────────────────────────────────

    @Test
    void summaryLeadsWithHighCount() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.4, "SELL", 80.0, 0.0)), 0);
        var s = HoldingReview.summary(f, 1);
        assertTrue(s.contains("必须处理"), s);
    }

    @Test
    void summaryCleanWhenNoFindings() {
        var f = HoldingReview.evaluate(List.of(h("A", 0.2, "BUY", 80.0, 20.0)), 0.8);
        var s = HoldingReview.summary(f.stream()
            .filter(x -> x.severity() != HoldingReview.Severity.INFO).toList(), 1);
        assertTrue(s.contains("一致") || s.contains("没有明显冲突"), s);
    }

    @Test
    void sortedPutsHighFirst() {
        var f = List.of(
            new HoldingReview.Finding("a", HoldingReview.Severity.INFO, "i", "", ""),
            new HoldingReview.Finding("b", HoldingReview.Severity.HIGH, "h", "", ""),
            new HoldingReview.Finding("c", HoldingReview.Severity.MEDIUM, "m", "", ""));
        assertEquals(List.of("h", "m", "i"),
            HoldingReview.sorted(f).stream().map(HoldingReview.Finding::what).toList());
    }

    /** 每条发现都必须给出"该做什么"——只有问题没有动作的建议等于没建议。 */
    @Test
    void everyFindingHasActionableTodo() {
        var f = HoldingReview.evaluate(List.of(
            h("A", 0.4, "SELL", 50.0, 5.0),
            h("B", 0.03, "BUY", 90.0, 40.0)), 0.3);
        for (var x : f) {
            assertFalse(x.todo() == null || x.todo().isBlank(), "缺动作: " + x);
        }
    }
}
