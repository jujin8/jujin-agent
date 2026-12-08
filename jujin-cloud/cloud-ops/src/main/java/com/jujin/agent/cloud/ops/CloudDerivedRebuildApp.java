package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.adapter.market.CloudDerivedDataRefresher;
import com.jujin.agent.cloud.adapter.market.CloudStockCatalog;
import com.jujin.agent.cloud.adapter.market.CloudStockClassification;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.market.AdjFactorPointCache;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresKlineStore;
import com.jujin.agent.cloud.store.market.PostgresMarketSnapshotStore;
import com.jujin.agent.cloud.store.market.PostgresSectorStore;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.precompute.MarketContextRebuilder;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;
import java.time.LocalDate;

/**
 * 运维命令：不刷新行情，单独重建派生表。
 *
 * <pre>
 * --from 2026-11-01 --to 2026-12-04
 * </pre>
 */
public final class CloudDerivedRebuildApp {

    private CloudDerivedRebuildApp() {}

    public static void main(String[] args) throws Exception {
        LocalDate from = null;
        LocalDate to = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--from" -> from = LocalDate.parse(args[++i]);
                case "--to" -> to = LocalDate.parse(args[++i]);
                default -> throw new IllegalArgumentException(
                    "用法: --from YYYY-MM-DD --to YYYY-MM-DD");
            }
        }
        if (from == null || to == null) {
            throw new IllegalArgumentException("必须同时提供 --from 和 --to");
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var kline = new PostgresKlineStore(database, versions, new AdjFactorPointCache());
            var market = new PostgresMarketSnapshotStore(database);
            var catalog = new CloudStockCatalog(database, versions);
            var sectors = new PostgresSectorStore(database, versions);
            String home = symbols.resolve("agent.cloud.home",
                Path.of(System.getProperty("user.home"), ".jujin-cloud-core").toString());
            var heat = new SectorHeatService(sectors, new com.jujin.agent.quant.factor.InMemorySectorHistory());
            var context = new MarketContextRebuilder(kline, market, heat);
            var deriver = new com.jujin.agent.market.derive.SectorDeriver(market,
                new CloudStockClassification(database), sectors);
            var refresher = new CloudDerivedDataRefresher(database, versions, market, deriver,
                context);
            refresher.rebuild(from, to);
            System.out.printf("derived rebuild done: %s → %s%n", from, to);
        }
    }
}
