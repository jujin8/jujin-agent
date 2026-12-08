package com.jujin.agent.local.market.health;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DataReadinessCheckerTest {

    @Test
    void allFiveReadyCountsUnionOfOverlappingGaps() {
        assertEquals(0,
            DataReadinessChecker.allFiveReadyCount(
                List.of("a", "b", "c", "d"),
                List.of("a"),             // no kline
                List.of("a", "b"),       // no fundamentals
                List.of("b", "c"),       // no news
                List.of("c", "d")));     // no fund flow
    }

    @Test
    void allFiveReadyKeepsStocksOutsideGapUnion() {
        assertEquals(1,
            DataReadinessChecker.allFiveReadyCount(
                List.of("a", "b", "c", "d"),
                List.of("a"), List.of("a"), List.of("b"), List.of("c")));
    }

    @Test
    void allFiveReadyNeverNegative() {
        assertEquals(0,
            DataReadinessChecker.allFiveReadyCount(
                List.of("a", "b"),
                List.of("a"), List.of("a", "b"), List.of("b"), List.of("a")));
    }
}
