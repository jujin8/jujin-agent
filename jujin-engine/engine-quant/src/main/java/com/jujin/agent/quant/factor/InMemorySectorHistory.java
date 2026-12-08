package com.jujin.agent.quant.factor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Empty default for hosts whose sector history is unavailable. */
public final class InMemorySectorHistory implements SectorHistoryPort {

    @Override public Map<String, SectorHeatService.SectorEntry> loadAsOf(LocalDate asOf) {
        return Map.of();
    }

    @Override public List<String> conceptTags(String code) { return List.of(); }
}
