package com.jujin.agent.analyst.profile;

import com.jujin.agent.data.port.DecisionHistoryPort.DecisionRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PM 档案的**统计口径** —— 这几个数字会被用来判断"这个 PM 准不准"，
 * 所以口径本身必须被钉死，而不是散在各个展示端各算各的。
 */
class PmProfileTest {

    private static DecisionRecord d(String action, Double ret) {
        return new DecisionRecord(LocalDate.of(2026, 11, 1), "CN", "600519", "value",
            "value", action, 30, 0.8, ret == null ? null : 5, ret, null, null,
            ret == null ? null : Instant.parse("2026-11-08T00:00:00Z"));
    }

    /** 未回填的不进胜率 —— 把 null 当 0 会把刚下的判断算成"零收益"。 */
    @Test
    void unfilledDecisionsAreNotCountedInHitRate() {
        var s = PmProfile.summarize(List.of(
            d("BUY", 0.05), d("BUY", 0.03), d("BUY", null), d("BUY", null)));

        assertEquals(4, s.total());
        assertEquals(2, s.backfilled(), "只有两条能判断对错");
        assertEquals(0.04, s.avgReturn(), 1e-9);
    }

    /** 看跌方向要"跌了"才算对 —— 否则 SELL 做对了会被算成错。 */
    @Test
    void sellIsHitWhenPriceFalls() {
        var s = PmProfile.summarize(List.of(
            d("SELL", -0.05), d("SELL", -0.03), d("BUY", -0.02)));

        assertEquals(3, s.backfilled());
        assertNull(s.hitRate(), "样本低于阈值不给百分比");
    }

    /** HOLD 没有可证伪的方向，不计入胜率。 */
    @Test
    void holdIsNotDirectional() {
        var records = new java.util.ArrayList<DecisionRecord>();
        for (int i = 0; i < 12; i++) records.add(d("HOLD", 0.01));
        var s = PmProfile.summarize(records);

        assertEquals(12, s.backfilled());
        assertNull(s.hitRate(), "全是 HOLD，没有方向样本");
        assertTrue(s.verdict().contains("方向样本只有 0"), s.verdict());
    }

    /** 样本够了才给胜率，并且口吻要说人话。 */
    @Test
    void hitRateAppearsOnlyWithEnoughSamples() {
        var records = new java.util.ArrayList<DecisionRecord>();
        for (int i = 0; i < 8; i++) records.add(d("BUY", 0.02));
        for (int i = 0; i < 2; i++) records.add(d("BUY", -0.01));
        var s = PmProfile.summarize(records);

        assertEquals(10, s.backfilled());
        assertEquals(0.8, s.hitRate(), 1e-9);
        assertTrue(s.verdict().contains("80%"), s.verdict());
        assertTrue(s.verdict().contains("方向感不错"), s.verdict());
    }

    /** 只有几条时明说"不能拿这个当能打"。 */
    @Test
    void smallSampleSaysSoExplicitly() {
        var s = PmProfile.summarize(List.of(d("BUY", 0.10), d("BUY", 0.08), d("BUY", 0.06)));

        assertNull(s.hitRate());
        assertTrue(s.verdict().contains("低于 " + PmProfile.MIN_SAMPLES_FOR_HIT_RATE),
            s.verdict());
    }

    @Test
    void emptyHistoryIsHonest() {
        var s = PmProfile.summarize(List.of());
        assertEquals(0, s.total());
        assertNull(s.hitRate());
        assertTrue(s.verdict().contains("还没有判断记录"));
    }

    /**
     * **校准读全量，展示读一页** —— 两者要的东西不同。
     *
     * <p>时间线是"给人翻的"，条数由调用方给；而校准/效果/样本外是"用过去拟合、看后来兑现"，
     * 窗口一旦固定（500 条也一样），结论就会随新数据滑动，而标签还叫"全量校准"。
     * 所以这里钉死：只有第一次（时间线）用调用方的条数，其余都按统计口径要。
     */
    @Test
    void calibrationReadsFullHistoryWhileTimelineReadsAPage() {
        var limits = new java.util.ArrayList<Integer>();
        com.jujin.agent.data.port.DecisionHistoryPort fake =
            (account, style, source, limit) -> {
                limits.add(limit);
                return List.of();
            };
        var profile = new PmProfile(fake);

        profile.dossier("local", "momentum", "backtest", 20);
        profile.historyFor("local", "momentum", "backtest");

        assertEquals(3, limits.size(), "dossier 两次（时间线 + 校准），historyFor 一次");
        assertEquals(20, limits.get(0).intValue(), "时间线用调用方给的条数");
        assertEquals(PmProfile.STATS_ROWS, limits.get(1).intValue(), "校准必须拿全量");
        assertEquals(PmProfile.STATS_ROWS, limits.get(2).intValue(), "效果/样本外必须拿全量");
        assertEquals(com.jujin.agent.data.port.DecisionHistoryPort.MAX_ROWS,
            PmProfile.STATS_ROWS, "统计口径就是端口的读取上限");
    }

    /** 按月份分组：履历读起来要有时间感。 */
    @Test
    void groupsByMonth() {
        var g = PmProfile.byMonth(List.of(
            new DecisionRecord(LocalDate.of(2026, 10, 5), "CN", "600519", "value", "v",
                "BUY", 10, 0.5, null, null, null, null, null),
            new DecisionRecord(LocalDate.of(2026, 10, 20), "CN", "000858", "value", "v",
                "SELL", 0, 0.5, null, null, null, null, null),
            new DecisionRecord(LocalDate.of(2026, 11, 2), "CN", "300750", "value", "v",
                "HOLD", 10, 0.5, null, null, null, null, null)));

        assertEquals(2, g.get("2026-10").size());
        assertEquals(1, g.get("2026-11").size());
    }
}
