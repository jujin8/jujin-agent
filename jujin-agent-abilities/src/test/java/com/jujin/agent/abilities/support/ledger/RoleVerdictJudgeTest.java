package com.jujin.agent.abilities.support.ledger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 角色判责的方向判据 —— **方向为主**（用户 2026-11-07 裁决）。
 *
 * <p>"涨多少"事后不可预判，所以只问"到 horizon 时是否还站在自己那一侧"。
 * 中性立场用 ±3% 噪声带，与 HOLD 同口径。
 */
class RoleVerdictJudgeTest {

    @Test
    void bullishNeedsPositiveReturn() {
        assertEquals(Boolean.TRUE, LedgerBackfill.directionHit("BULLISH", 0.001));
        assertEquals(Boolean.FALSE, LedgerBackfill.directionHit("BULLISH", -0.05));
        // 平盘不算看对（没站在"涨"那一侧）
        assertEquals(Boolean.FALSE, LedgerBackfill.directionHit("BULLISH", 0.0));
    }

    @Test
    void bearishNeedsNegativeReturn() {
        assertEquals(Boolean.TRUE, LedgerBackfill.directionHit("BEARISH", -0.01));
        assertEquals(Boolean.FALSE, LedgerBackfill.directionHit("BEARISH", 0.02));
    }

    /** 中性只要求"没有大行情"，±3% 与 HOLD 同口径。 */
    @Test
    void neutralUsesNoiseBand() {
        assertEquals(Boolean.TRUE, LedgerBackfill.directionHit("NEUTRAL", 0.029));
        assertEquals(Boolean.TRUE, LedgerBackfill.directionHit("NEUTRAL", -0.031 + 0.001));
        assertEquals(Boolean.FALSE, LedgerBackfill.directionHit("NEUTRAL", 0.05));
        assertEquals(Boolean.FALSE, LedgerBackfill.directionHit("NEUTRAL", -0.08));
    }

    /** 立场缺失 → 判不了，不能当"错"（否则未知会被算成失误）。 */
    @Test
    void unknownStanceIsInconclusive() {
        assertNull(LedgerBackfill.directionHit(null, 0.05));
        assertNull(LedgerBackfill.directionHit("WHATEVER", 0.05));
    }
}
