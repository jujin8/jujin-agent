package com.jujin.agent.judgment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 心法生成的**文本与 id 规则**（不用 DB 就能守住的部分）。
 *
 * <p>为什么重要：心法条目会进 prompt。id 拼错 → 去重失效（同一假设反复提出）；
 * 切片名拼错 → 注入时说的条件与实际统计口径不一致，模型会照着错的条件调判断。
 */
class PlaybookGateTest {

    @Test
    void sliceKeyIsSelfExplaining() {
        assertEquals("down", PlaybookGenerator.sliceKeyOf("sentiment@down"));
        assertEquals("high", PlaybookGenerator.sliceKeyOf("hot_money@high"));
        assertEquals("all", PlaybookGenerator.sliceKeyOf("sentiment"));
        assertEquals("all", PlaybookGenerator.sliceKeyOf("sentiment@"));
        assertEquals("all", PlaybookGenerator.sliceKeyOf(null));
    }

    @Test
    void baseRoleStripsSlice() {
        assertEquals("sentiment", PlaybookGenerator.baseRole("sentiment@down"));
        assertEquals("hot_money", PlaybookGenerator.baseRole("hot_money@high"));
        assertEquals("sentiment", PlaybookGenerator.baseRole("sentiment"));
    }

    @Test
    void candidateIdIncludesSliceDimension() {
        String pos = PlaybookGenerator.idOf("pos", "sentiment@high", "BULLISH");
        String vol = PlaybookGenerator.idOf("vol", "sentiment@high", "BULLISH");
        assertNotEquals(pos, vol, "pos=high 与 vol=high 是两个独立切片");
        assertTrue(pos.contains(":pos:"));
        assertTrue(vol.contains(":vol:"));
    }

    /** 门槛常量必须收敛：低于 8 例不生成、命中率高于 35% 不算系统性偏错。 */
    @Test
    void thresholdsAreConservative() {
        assertTrue(PlaybookGenerator.MIN_SAMPLES >= 8, "样本下限不能太低，否则噪声会被当规律");
        assertTrue(PlaybookGenerator.MAX_HIT_RATE <= 0.35, "命中率门槛太宽会把正常抖动当错误");
        assertTrue(PlaybookGenerator.MIN_HOLDOUT >= 3, "后段样本太少，时间外检验没有意义");
        assertTrue(PlaybookGenerator.MAX_HOLDOUT_HIT_RATE >= PlaybookGenerator.MAX_HIT_RATE,
            "后段门槛应略宽于总体（样本更小），但不能反过来");
    }
}
