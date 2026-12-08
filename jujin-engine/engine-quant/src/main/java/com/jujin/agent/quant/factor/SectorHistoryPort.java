package com.jujin.agent.quant.factor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Historical sector snapshots and concept tags for as-of factor calculation. */
public interface SectorHistoryPort {

    Map<String, SectorHeatService.SectorEntry> loadAsOf(LocalDate asOf);

    List<String> conceptTags(String code);
}
