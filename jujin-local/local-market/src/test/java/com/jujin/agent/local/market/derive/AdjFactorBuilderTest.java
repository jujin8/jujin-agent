package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.local.market.derive.AdjFactorBuilder;

import com.jujin.agent.storage.model.DividendRecord;

import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.FactorPoint;

/**
 * 复权因子合并推导的纯逻辑回归 — 以宁德时代 2024-04-30 事件的真实现场为 fixture。
 *
 * <p>现场数据（实测 2026-10）：
 * <ul>
 *   <li>东财分红记录：2024-04-30「10派20.11元」→ 每股派息 2.011，无送转；
 *       除权日前（2024-04-29）真实收盘 209.63 → 旧公式倍率 1.009687</li>
 *   <li>腾讯/新浪前复权序列在同事件隐含倍率 1.023722 / 1.024509</li>
 *   <li>两源在更早的 2023-04-26 事件上一致（倍率 1.8120）</li>
 * </ul>
 * 合并规则：腾讯能检测到的事件用新浪倍率，东财记录只补腾讯漏掉的小事件。
 */
class AdjFactorBuilderTest {

    /**
     * 新浪累计因子点（f 随时间递减，最新=1.0）——用宁德时代争议事件的真实值：
     * 2023-04-26 f=1.0741914 → 2024-04-30 f=1.0484948；
     * 区间倍率 f(前)/f(后)=1.024509 即两源争议的"腾讯/新浪口径"幅度
     * （东财记录口径只有 1.009687）。
     */
    private static final double SI_F2023 = 1.0741914;
    private static final double SI_EVENT_MULT = 1.024509;
    private static final double SI_F2024 = SI_F2023 / SI_EVENT_MULT;

    private static List<FactorPoint> magnitudePts() {
        return List.of(
            new FactorPoint(LocalDate.of(2023, 4, 26), SI_F2023),
            new FactorPoint(LocalDate.of(2024, 4, 30), SI_F2024));
    }

    /** 东财事件：2024-04-30 每股派息 2.011（=20.11/10），无送转。 */
    private static DividendRecord div10派20() {
        return new DividendRecord(
            LocalDate.of(2024, 4, 30), 0, 0, 2.011);
    }

    /** 真实价日 K 线：除权日前一交易日收盘 209.63（另可按需加）。 */
    private static List<KLineBar> bars(LocalDate... extraDates) {
        var list = new ArrayList<KLineBar>();
        list.add(bar(LocalDate.of(2024, 4, 29), 209.63));
        for (LocalDate d : extraDates) list.add(bar(d, 209.63));
        return list;
    }

    private static KLineBar bar(LocalDate d, double close) {
        var p = BigDecimal.valueOf(close);
        return new KlineStore.Bar(d, p, p, p, p, 1000L, BigDecimal.ONE);
    }

    @Test
    void tencentMagnitudeWinsWhenEventIsDetectable() {
        var pts = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), magnitudePts()).points();
        assertEquals(1, pts.size(), "只有一个事件");
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(0).date());
        // 倍率取新浪的 1.024509（与新浪 1.0245 一致），而非东财自算的 1.009687
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void eastMoneyFillsEventsTencentCannotSee() {
        // 2024-07-01 小额派息（每股 0.5，占价 ~0.24%）— 幅度源无对应点，必须用东财公式
        var divs = List.of(
            div10派20(),
            new DividendRecord(LocalDate.of(2024, 7, 1), 0, 0, 0.5));
        var pts = AdjFactorBuilder.buildDetailed(divs, bars(LocalDate.of(2024, 6, 28)), magnitudePts()).points();
        assertEquals(2, pts.size(), "两个事件都要保留");
        // 按日期升序：先 04-30（新浪倍率），后 07-01（东财公式，倍率累计在前者之上）
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(0).date());
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
        assertEquals(LocalDate.of(2024, 7, 1), pts.get(1).date());
        double smallMult = 209.63 / (209.63 - 0.5);
        assertEquals(SI_EVENT_MULT * smallMult, pts.get(1).factor(), 1e-6);
    }

    @Test
    void eastMoneyOnlyEventFallsBackToOwnFormula() {
        // 腾讯完全检测不到 → 退化为东财公式，与旧实现等价（回归兼容）
        var pts = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), List.of()).points();
        assertEquals(1, pts.size());
        assertEquals(209.63 / (209.63 - 2.011), pts.get(0).factor(), 1e-9);
    }

    @Test
    void twoEastMoneyEventsInOneTencentIntervalCountOnce() {
        // 同一腾讯区间内的两个东财事件：区间倍率只计一次，第二个记 1.0（防重复调整）
        var divs = List.of(
            div10派20(),
            new DividendRecord(LocalDate.of(2024, 5, 2), 0, 0, 1.0));
        var pts = AdjFactorBuilder.buildDetailed(divs, bars(), magnitudePts()).points();
        assertEquals(1, pts.size(), "区间倍率覆盖两个事件");
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void tencentOnlyEventIsNotDropped() {
        // 东财漏记、腾讯检测到的事件必须保留，否则复权序列断裂
        var pts = AdjFactorBuilder.buildDetailed(new ArrayList<>(), bars(), magnitudePts()).points();
        assertEquals(1, pts.size());
        // 事件日 = 新因子生效的那个腾讯点（2024-04-30），倍率 = 区间倍率
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(0).date());
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void noEventsNoPoints() {
        assertTrue(AdjFactorBuilder.buildDetailed(List.of(), List.of(), List.of()).points().isEmpty());
        // 只有腾讯源：产出其区间倍率（1 个可算区间）
        assertEquals(1, AdjFactorBuilder.buildDetailed(List.of(), List.of(), magnitudePts()).points().size());
    }

    @Test
    void dividendWithoutPreCloseIsSkipped() {
        // 除权日前后都取不到收盘价（新上市/长期停牌）→ 该事件跳过，不产出错误倍率
        var divs = List.of(
            new DividendRecord(LocalDate.of(2024, 3, 1), 0, 0, 1.0));
        var pts = AdjFactorBuilder.buildDetailed(divs, List.<KLineBar>of(), List.of()).points();
        assertTrue(pts.isEmpty(), "取不到前收盘价时必须跳过而非瞎算");
    }

    // ═══════════════════════════════════════════════════════════════
    // 合并可信性（2026-10-16 事故回归：静默退回旧口径 = 重推"零效果"）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 健康合并必须标记为可信 —— 否则调用方（重推/实时采集）会一律拒写，口径永远升不上去。
     */
    @Test
    void healthyMergeIsTrusted() {
        var r = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), magnitudePts());
        assertTrue(r.mergedTrusted(), "健康合并不该被判为不可信: " + r.note());
        assertTrue(r.note().isEmpty(), "可信时原因应为空串");
        assertEquals(SI_EVENT_MULT, r.points().get(0).factor(), 1e-6);
    }

    /**
     * 健全性闸门拦下（合并序列非单调）必须显式标记不可信，并给出纯东财退路。
     *
     * <p>事故现场：闸门退回旧口径是静默的，外部无法区分"合并成功"与"整体退回"——
     * 全市场重推可以 0 异常、0 变化，磁盘口径丝毫未变却报成功。
     * 调用方（{@code AdjFactorRebuildService}/{@code TencentFqKLineAdapter}）
     * 据此<b>不写盘</b>，绝不把退路口径覆盖到磁盘。
     */
    @Test
    void gateTripMarksResultUntrusted() {
        // 幅度源因子"递增"是非物理的（C ∝ 1/f）→ 区间倍率 <1 → 累计因子掉头向下
        var badMagnitude = List.of(
            new FactorPoint(LocalDate.of(2023, 4, 26), 1.00),
            new FactorPoint(LocalDate.of(2024, 4, 30), 1.05),
            new FactorPoint(LocalDate.of(2025, 4, 30), 1.20));
        var divs = List.of(
            div10派20(),
            new DividendRecord(LocalDate.of(2025, 4, 30), 0, 0, 2.0));
        var r = AdjFactorBuilder.buildDetailed(divs, bars(LocalDate.of(2025, 4, 29)), badMagnitude);

        assertFalse(r.mergedTrusted(), "非单调结果必须被判为不可信");
        assertTrue(r.note().contains("退回纯东财口径"), r.note());
        // 退路 = 纯东财公式（旧口径），不是坏序列
        assertEquals(2, r.points().size());
        double m1 = 209.63 / (209.63 - 2.011);
        assertEquals(m1, r.points().get(0).factor(), 1e-9);
        assertEquals(m1 * 209.63 / (209.63 - 2.0), r.points().get(1).factor(), 1e-9);
    }

    /**
     * 幅度源无有效点时，合并结果与纯东财推导等价 —— 判为"可信"但由<b>调用方</b>
     * 按"幅度源不可用"处理（重推返回 skipped 且不写盘、实时采集只告警）。
     *
     * <p>这是本轮修复的关键分工：builder 只负责"算得对不对"，"该不该写盘"由调用方判定。
     */
    @Test
    void emptyMagnitudeSourceIsEmEquivalentAndCallerHandles() {
        var r = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), List.of());
        assertTrue(r.mergedTrusted(), "无幅度源属数据所限，builder 层不算不健全");
        assertEquals(1, r.points().size());
        assertEquals(209.63 / (209.63 - 2.011), r.points().get(0).factor(), 1e-9);
    }
}
