package com.jujin.agent.judgment;

import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 置信度校准：**按回填收益纠正自评**。
 *
 * <p>三条安全阀各有用例：样本不足不校准、桶内样本少就向原值收缩、HOLD 不参与。
 * 还有一个容易被忽略的度量问题：整体平移不改变排序，所以"效果"必须看**筛出来的那批**。
 */
class ConfidenceCalibratorTest {

    private static DecisionRecord d(String action, double conf, double ret) {
        return new DecisionRecord(LocalDate.of(2026, 11, 1), "CN", "600519", "value",
            "value", action, 25, conf, 5, ret, null, null, Instant.parse("2026-11-08T00:00:00Z"), "OK", 7);
    }

    /** 样本不足时**原样返回** —— 拿 3 条数据校准比不校准更危险。 */
    @Test
    void tooFewSamplesMeansNoCalibration() {
        var cal = ConfidenceCalibrator.fit(List.of(d("BUY", 0.9, -0.03), d("BUY", 0.9, -0.02)));

        assertFalse(cal.applicable());
        assertEquals(0.9, cal.calibrate(0.9), 1e-9);
        assertTrue(cal.verdict().contains("低于"), cal.verdict());
    }

    /** 过度自信：0.9 那档实际只有 2 成对 → 校准后应明显下调，但不越界。 */
    @Test
    void overconfidenceShrinksHighConfidence() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.9, i < 2 ? 0.03 : -0.02));
        var cal = ConfidenceCalibrator.fit(records);

        assertTrue(cal.applicable());
        double after = cal.calibrate(0.9);
        assertTrue(after < 0.9, "过度自信要下调: " + after);
        assertTrue(after >= 0.65, "单次校准不该过头（±0.25 上限）: " + after);
    }

    /** 校准不足（0.6 那档实际 8 成对）→ 应上调。 */
    @Test
    void underconfidenceRaisesLowConfidence() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.55, i < 8 ? 0.02 : -0.01));
        var cal = ConfidenceCalibrator.fit(records);

        assertTrue(cal.calibrate(0.55) > 0.55, "校准不足要上调");
    }

    /** 桶内只有 1 条时向原值收缩：1 条命中率 100% 不能当真理。 */
    @Test
    void sparseBucketShrinksTowardRaw() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.62, 0.02));   // 6.x 档 10 条全对
        records.add(d("BUY", 0.95, 0.02));                                 // 9.x 档只有 1 条
        var cal = ConfidenceCalibrator.fit(records);

        double after = cal.calibrate(0.95);
        assertTrue(after < 1.0, "不应因为 1 条就顶到 1.0");
        assertTrue(Math.abs(after - 0.95) < 0.2, "稀疏桶要向原值靠: " + after);
    }

    /** HOLD 没有可证伪方向，不参与校准。 */
    @Test
    void holdIsExcluded() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 12; i++) records.add(d("HOLD", 0.9, 0.02));
        var cal = ConfidenceCalibrator.fit(records);

        assertEquals(0, cal.samples(), "HOLD 不该计入方向样本");
        assertEquals(0.9, cal.calibrate(0.9), 1e-9);
    }

    /** 未回填的不参与（没有"对不对"）。 */
    @Test
    void unfilledIsExcluded() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 12; i++) {
            records.add(new DecisionRecord(LocalDate.of(2026, 11, 1), "CN", "600519", "value",
                "value", "BUY", 25, 0.9, 5, null, null, null, null, "OK", 7));
        }
        var cal = ConfidenceCalibrator.fit(records);
        assertEquals(0, cal.samples());
        assertFalse(cal.applicable());
    }

    /**
     * **效果要按"筛出来的那批"比**。
     *
     * <p>整体平移不改变排序 —— 拿全体平均胜率说事，校准前后一定是同一个数。
     * 真正的差别是：用校准后的分去筛高置信，选中的那批更准。
     */
    /** 一条都没选出时，胜率必须是 null 而不是 0%（"什么都没选" ≠ "选出来的全错"）。 */
    @Test
    void emptySelectionHasNoRate() {
        var records = new ArrayList<DecisionRecord>();
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.55, 0.02));
        var cal = ConfidenceCalibrator.fit(records);

        var eff = ConfidenceCalibrator.effect(records, cal, 0.9);
        assertEquals(0, eff.rawSelected());
        assertNull(eff.rawHitRate(), "没选出东西就没有胜率可言");
        assertTrue(eff.verdict().contains("无样本") || eff.verdict().contains("没有"), eff.verdict());
    }

    @Test
    void effectComparesTheSelectedSubset() {
        var records = new ArrayList<DecisionRecord>();
        // 0.9 档：10 条只对 2 条（虚高）；0.65 档：10 条全对（被低估）
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.9, i < 2 ? 0.03 : -0.02));
        for (int i = 0; i < 10; i++) records.add(d("BUY", 0.65, 0.02));
        var cal = ConfidenceCalibrator.fit(records);

        var eff = ConfidenceCalibrator.effect(records, cal, 0.7);
        assertEquals(10, eff.rawSelected(), "按原始分：只有 0.9 那档过线");
        assertEquals(0.2, eff.rawHitRate(), 1e-9, "而这档的胜率只有 20%");
        assertNotNull(eff.calibratedHitRate(), eff.verdict());
        assertTrue(eff.calibratedSelected() > 0, eff.verdict());
        assertTrue(eff.calibratedHitRate() > eff.rawHitRate(),
            "校准后筛出来的那批应更准: " + eff.verdict());
    }
}
