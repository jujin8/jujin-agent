package com.jujin.agent.assess.profile;

import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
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
            ret == null ? null : Instant.parse("2026-11-08T00:00:00Z"), "OK", 7);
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
    /**
     * **只读一次**：统计要整段历史，展示只是它的前 limit 条。
     *
     * <p>曾经读两遍（一次 limit、一次全量），而且 `summary` 用的是第一份 ——
     * 同一个响应里两个窗口、一个标签。这条测试把这个结构钉死。
     */
    @Test
    void dossierReadsHistoryOnceAndSlicesTimeline() {
        var limits = new java.util.ArrayList<Integer>();
        var many = new java.util.ArrayList<DecisionRecord>();
        for (int i = 0; i < 30; i++) many.add(d("BUY", 0.01));   // as_of DESC：前段最新
        com.jujin.agent.storage.port.DecisionHistoryPort fake =
            (account, style, source, limit) -> {
                limits.add(limit);
                return many.subList(0, Math.min(limit, many.size()));
            };
        var profile = new PmProfile(fake);

        var dossier = profile.dossier("local", "momentum", "backtest", 5);

        assertEquals(1, limits.size(), "一个档案只查一次库");
        assertEquals(com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS,
            limits.get(0).intValue(), "读的是统计口径（整段历史）");
        assertEquals(5, dossier.timeline().size(), "时间线取前 limit 条");
        assertEquals(30, dossier.summary().total(), "summary 用全量，不是展示窗口");
    }

    /** 失败质量样本不进入统计，但质量分布要可见。 */
    @Test
    void failedQualityIsExcludedFromStats() {
        var failed = new DecisionRecord(LocalDate.of(2026, 11, 2), "CN", "600519", "value",
            "value", "HOLD", 0, 0.0, null, null, null, null, null, "FAILED", 0);
        var s = PmProfile.summarize(List.of(failed));
        assertEquals(1, s.total());
        assertEquals(0, s.backfilled(), "失败诊断不是可用判断");
        assertEquals(1, s.excluded());
        assertEquals(java.util.Map.of("FAILED", 1), s.qualityCounts());
        assertTrue(s.verdict().contains("质量不可用"), s.verdict());
    }

    /** confidence=0 只影响校准，不影响有结果的方向胜率。 */
    @Test
    void unknownConfidenceStillCountsForDirectionHitRate() {
        var records = new java.util.ArrayList<DecisionRecord>();
        for (int i = 0; i < 10; i++) {
            records.add(new DecisionRecord(LocalDate.of(2026, 11, 1), "CN", "600519", "value",
                "value", "BUY", 20, 0.0, 5, 0.02, null, null,
                Instant.parse("2026-11-08T00:00:00Z"), "OK", 7));
        }
        var s = PmProfile.summarize(records);
        assertEquals(10, s.backfilled());
        assertEquals(1.0, s.hitRate(), 1e-9);
        assertEquals(10, s.unknownConfidence());
        assertEquals(0, s.excluded());
    }

}
