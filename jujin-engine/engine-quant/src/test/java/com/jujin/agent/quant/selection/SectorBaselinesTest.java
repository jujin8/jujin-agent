package com.jujin.agent.quant.selection;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SectorBaselinesTest {

    @Test
    void effectiveWindowsClampToAvailableDays() {
        assertArrayEquals(new int[]{5}, SectorBaselines.effectiveWindows(new int[]{5, 20, 60}, 10));
        assertArrayEquals(new int[]{3}, SectorBaselines.effectiveWindows(new int[]{20, 60}, 3));
        assertArrayEquals(new int[]{1, 5}, SectorBaselines.effectiveWindows(new int[]{1, 5}, 10));
    }

    @Test
    void marketWindowMeansUseEqualOrCapWeights() {
        var history = SectorTestFixtures.history();
        var classifications = SectorTestFixtures.classifications();

        var equal = SectorBaselines.marketWindowMeans(classifications, history,
            new int[]{2}, SectorAggregator.Weighting.EQUAL, Map.of(), false);
        assertEquals((0.21 + 0.44 + 0.1025) / 3, equal.get(2), 1e-9);

        var mcaps = Map.of("A", 3.0, "B", 1.0);
        var weighted = SectorBaselines.marketWindowMeans(classifications, history,
            new int[]{2}, SectorAggregator.Weighting.MCAP, mcaps, false);
        assertEquals((0.21 * 3 + 0.44) / 4, weighted.get(2), 1e-9);
    }

    @Test
    void industryBaselinesExposeWindowAndLatestMeans() {
        var baselines = SectorBaselines.industryBaselines(SectorTestFixtures.classifications(),
            SectorTestFixtures.history(), new int[]{2}, SectorAggregator.Weighting.EQUAL,
            Map.of(), false);

        assertEquals(0.325, baselines.windows().get("Ind1").get(2), 1e-9);
        assertEquals(0.1025, baselines.windows().get("Ind2").get(2), 1e-9);
        assertEquals(0.15, baselines.latest().get("Ind1"), 1e-9);
        assertEquals(0.05, baselines.latest().get("Ind2"), 1e-9);
    }
}
