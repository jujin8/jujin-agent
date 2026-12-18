package com.jujin.agent.cloud.http;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineMaintenancePort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.http.dto.DataOpsViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

/** Cloud 行情体检端点：覆盖/缺口读取 active PostgreSQL bars。 */
public final class CloudDataHandlers {

    private CloudDataHandlers() {}

    public static final class Stats implements RouteHandler {
        private final KlineReadPort klines;
        private final KlineMaintenancePort maintenance;

        @Inject
        public Stats(KlineReadPort klines, KlineMaintenancePort maintenance) {
            this.klines = klines;
            this.maintenance = maintenance;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            int gapTolerance = intParam(ctx, "gapTolerance", 5);
            var identity = StockIdentity.of(code, Market.detect(code));
            var gaps = maintenance.detectGaps(identity.code(), identity.market(),
                KlinePeriod.DAILY, gapTolerance);
            long bars = klines.count(identity.code(), identity.market(), KlinePeriod.DAILY);
            boolean indexPath = bars == 0
                && maintenance.countIndex(code, identity.market(), KlinePeriod.DAILY) > 0;
            ctx.sendJson(200, new DataOpsViews.Stats(
                code, bars, indexPath, gapTolerance, gaps.size(),
                gaps.stream().limit(20).map(LocalDate::toString).toList(),
                "postgres:cloud_bars"));
        }
    }

    public static final class Freshness implements RouteHandler {
        private final KlineReadPort klines;

        @Inject
        public Freshness(KlineReadPort klines) {
            this.klines = klines;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            var lastDate = klines.latestDate(code, Market.detect(code), KlinePeriod.DAILY);
            boolean fresh = lastDate.map(d -> !d.isBefore(MarketTime.today().minusDays(1)))
                .orElse(false);
            ctx.sendJson(200, new DataOpsViews.Freshness(
                code, fresh, lastDate.map(LocalDate::toString).orElse("none"),
                MarketTime.today().toString()));
        }
    }
}
