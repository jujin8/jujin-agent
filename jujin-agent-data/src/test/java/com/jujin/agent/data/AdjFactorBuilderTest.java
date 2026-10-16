package com.jujin.agent.data;

import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复权因子合并推导的纯逻辑回归 — 以宁德时代 2024-04-30 事件的真实现场为 fixture。
 *
 * <p>现场数据（实测 2026-10）：
 * <ul>
 *   <li>东财分红记录：2024-04-30「10派20.11元」→ 每股派息 2.011，无送转；
 *       除权日前（2024-04-29）真实收盘 209.63 → 旧公式倍率 1.009687</li>
 *   <li>新浪前复权序列在同事件隐含倍率 1.024509（腾讯 1.023722 已弃用：老数据呈负值）</li>
 *   <li>两源在更早的 2023-04-26 事件上一致（倍率 1.8120）</li>
 * </ul>
 * 合并规则：幅度源能检测到的事件用新浪倍率，东财记录只补幅度源漏掉的小事件。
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

    private static List<AdjFactorStore.FactorPoint> magnitudePts() {
        return List.of(
            new AdjFactorStore.FactorPoint(LocalDate.of(2023, 4, 26), SI_F2023),
            new AdjFactorStore.FactorPoint(LocalDate.of(2024, 4, 30), SI_F2024));
    }

    /** 东财事件：2024-04-30 每股派息 2.011（=20.11/10），无送转。 */
    private static EastMoneyDividendClient.DividendRecord div10派20() {
        return new EastMoneyDividendClient.DividendRecord(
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
    void magnitudeWinsWhenEventIsDetectable() {
        var pts = AdjFactorBuilder.build(List.of(div10派20()), bars(), magnitudePts());
        assertEquals(1, pts.size(), "只有一个事件");
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(0).date());
        // 倍率取新浪的 1.024509（与新浪 1.0245 一致），而非东财自算的 1.009687
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void eastMoneyFillsEventsTencentCannotSee() {
        // 2024-07-01 小额派息（每股 0.5，占价 ~0.24%）— 幅度源检测不到，必须用东财公式
        var divs = List.of(
            div10派20(),
            new EastMoneyDividendClient.DividendRecord(LocalDate.of(2024, 7, 1), 0, 0, 0.5));
        var pts = AdjFactorBuilder.build(divs, bars(LocalDate.of(2024, 6, 28)), magnitudePts());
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
        // 幅度源完全检测不到 → 退化为东财公式，与旧实现等价（回归兼容）
        var pts = AdjFactorBuilder.build(List.of(div10派20()), bars(), List.of());
        assertEquals(1, pts.size());
        assertEquals(209.63 / (209.63 - 2.011), pts.get(0).factor(), 1e-9);
    }

    @Test
    void twoEastMoneyEventsInOneMagnitudeIntervalCountOnce() {
        // 同一幅度源区间内的两个东财事件：区间倍率只计一次，第二个记 1.0（防重复调整）
        var divs = List.of(
            div10派20(),
            new EastMoneyDividendClient.DividendRecord(LocalDate.of(2024, 5, 2), 0, 0, 1.0));
        var pts = AdjFactorBuilder.build(divs, bars(), magnitudePts());
        assertEquals(1, pts.size(), "区间倍率覆盖两个事件");
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void magnitudeOnlyEventIsNotDropped() {
        // 东财漏记、幅度源检测到的事件必须保留，否则复权序列断裂
        var pts = AdjFactorBuilder.build(new ArrayList<>(), bars(), magnitudePts());
        assertEquals(1, pts.size());
        // 事件日 = 新因子生效的那个幅度源点（2024-04-30），倍率 = 区间倍率
        assertEquals(LocalDate.of(2024, 4, 30), pts.get(0).date());
        assertEquals(SI_EVENT_MULT, pts.get(0).factor(), 1e-6);
    }

    @Test
    void noEventsNoPoints() {
        assertTrue(AdjFactorBuilder.build(List.of(), List.of(), List.of()).isEmpty());
        // 只有幅度源：产出其区间倍率（1 个可算区间）
        assertEquals(1, AdjFactorBuilder.build(List.of(), List.of(), magnitudePts()).size());
    }

    @Test
    void dividendWithoutPreCloseIsSkipped() {
        // 除权日前后都取不到收盘价（新上市/长期停牌）→ 该事件跳过，不产出错误倍率
        var divs = List.of(
            new EastMoneyDividendClient.DividendRecord(LocalDate.of(2024, 3, 1), 0, 0, 1.0));
        var pts = AdjFactorBuilder.build(divs, List.<KLineBar>of(), List.of());
        assertTrue(pts.isEmpty(), "取不到前收盘价时必须跳过而非瞎算");
    }

    // ═══════════════════════════════════════════════════════════════
    // 退化可见性（2026-10-16 事故回归）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 幅度源为空时必须显式标记退化。
     *
     * <p>事故现场：新浪响应体异常时 {@code SinaAdjFactorClient.parse()} 返回空列表
     * （只打 WARN），合并于是退化为纯东财口径 → 结果与磁盘同内容 →
     * {@code samePoints} 判"无变化" → 不写盘也不计异常。全市场重推因此可以
     * "0 异常而 0 变化"，磁盘口径丝毫未变却显示成功。
     */
    @Test
    void degradedRunIsReportedWhenMagnitudeSourceIsEmpty() {
        var r = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), List.of());
        assertTrue(r.fallback(), "幅度源为空必须标记退化，不能静默");
        assertTrue(r.fallbackReason().contains("幅度源为空"), r.fallbackReason());
        // 退化结果 = 旧东财口径倍率，而非新浪的 1.024509
        assertEquals(1, r.points().size());
        assertEquals(209.63 / (209.63 - 2.011), r.points().get(0).factor(), 1e-9);
    }

    /** 健康合并不得被误标退化（否则统计失去意义）。 */
    @Test
    void healthyMergeIsNotMarkedDegraded() {
        var r = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), magnitudePts());
        assertFalse(r.fallback(), r.fallbackReason());
        assertEquals(SI_EVENT_MULT, r.points().get(0).factor(), 1e-6);
    }

    /** 健全性闸门拦截（累计因子非单调）必须标记退化并退回旧口径。 */
    @Test
    void sanityGateTripIsReported() {
        // 幅度源因子"递增"是非物理的（C ∝ 1/f），会让累计因子掉头向下
        var badMagnitude = List.of(
            new AdjFactorStore.FactorPoint(LocalDate.of(2023, 4, 26), 1.00),
            new AdjFactorStore.FactorPoint(LocalDate.of(2024, 4, 30), 1.10),
            new AdjFactorStore.FactorPoint(LocalDate.of(2025, 4, 30), 1.20));
        var r = AdjFactorBuilder.buildDetailed(List.of(div10派20()), bars(), badMagnitude);
        assertTrue(r.fallback(), "非单调结果必须被拦下并标记");
        assertTrue(r.fallbackReason().contains("健全性闸门"), r.fallbackReason());
        // 退回旧口径（东财公式），绝不写坏序列
        assertEquals(209.63 / (209.63 - 2.011), r.points().get(0).factor(), 1e-9);
    }
}
