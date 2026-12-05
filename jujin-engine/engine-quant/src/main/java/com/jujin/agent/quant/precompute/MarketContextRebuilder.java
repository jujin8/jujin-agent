package com.jujin.agent.quant.precompute;

import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/** 公开入口：只重建一段时间的 market_context，不触发个股因子/技术指标计算。 */
public final class MarketContextRebuilder {

    private final MarketContextPrecomputer delegate;

    @Inject
    public MarketContextRebuilder(KlineReadPort klineStore, MarketSnapshotPort marketStore,
                                  SectorHeatService sectorHeatService) {
        this.delegate = new MarketContextPrecomputer(klineStore, marketStore, sectorHeatService);
    }

    public void rebuild(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return;
        delegate.precompute(from, to);
    }
}
