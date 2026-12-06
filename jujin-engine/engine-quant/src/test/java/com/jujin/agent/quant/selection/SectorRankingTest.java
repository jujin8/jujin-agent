package com.jujin.agent.quant.selection;

import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SectorRankingTest {

    @Test
    void aggregateAllFiltersByMinMembers() {
        var all = rankAll(0);
        assertEquals(2, all.size(), "minMembers=0 时保留全部有行情的板块");

        var filtered = rankAll(2);
        assertEquals(1, filtered.size());
        assertEquals("Ind1", filtered.get(0).base().name());
    }

    @Test
    void ranksPeerSectorsByWindowReturn() {
        var peers = rankAll(0);
        var series = new SectorSeriesCalculator.Series("Ind1", List.of(),
            0, 0, Map.of(2, 0.25), Map.of(), 2, 0, false);

        var ranks = SectorRanking.ranks(series, peers, new int[]{2, 5}, 2);

        assertEquals(new SectorRanking.Rank(2, 2), ranks.get(2),
            "Ind1 的 32.5% 高于目标的 25%，排在 Small 之后");
        assertFalse(ranks.containsKey(5), "窗口超过已有交易日时不产生名次");
    }

    @Test
    void availableWindowWithoutPeersStillCountsItself() {
        var series = new SectorSeriesCalculator.Series("Ind1", List.of(),
            0, 0, Map.of(2, 0.30), Map.of(), 2, 0, false);

        var ranks = SectorRanking.ranks(series, List.of(), new int[]{2}, 2);

        assertEquals(new SectorRanking.Rank(1, 0), ranks.get(2));
    }

    private static List<SectorAggregator.MultiAgg> rankAll(int minMembers) {
        return SectorRanking.aggregateAll(StockClassificationPort.Kind.INDUSTRY,
            SectorTestFixtures.classifications(), SectorTestFixtures.history(),
            new int[]{2}, Map.of(), false, SectorAggregator.Weighting.EQUAL, Map.of(),
            false, Map.of(), Map.of(), minMembers);
    }
}
