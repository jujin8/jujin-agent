package com.jujin.agent.cloud.http;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.derive.SectorAccelerationService;
import com.jujin.agent.market.derive.SectorHeat;
import com.jujin.agent.market.service.SectorFreshness;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.agent.http.dto.QuantViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

/** Cloud 板块趋势/加速度端点：与 local 同响应形状，数据来自 PostgreSQL 板块快照。 */
public final class CloudSectorHandlers {

    private CloudSectorHandlers() {}

    public static final class SectorTrend implements RouteHandler {
        private final SectorPort sectors;

        @Inject
        public SectorTrend(SectorPort sectors) {
            this.sectors = sectors;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String source = queryParam(ctx, "source", "eastmoney");
            String type = queryParam(ctx, "type", "concept");
            int topN = intParam(ctx, "topN", 10);
            String fromStr = queryParam(ctx, "from", null);
            String toStr = queryParam(ctx, "to", null);
            LocalDate to;
            LocalDate from;
            if (toStr != null && !toStr.isBlank()) {
                to = dateParam(toStr, MarketTime.today(), "to");
                from = dateParam(fromStr, to.minusDays(30), "from");
            } else {
                to = MarketTime.today();
                from = to.minusDays(intParam(ctx, "days", 30));
            }
            var data = sectors.query(source, type, from, to);
            String actualSource = source;
            if (data.isEmpty() && !"derived".equals(source)) {
                var fallback = sectors.query("derived", type, from, to);
                if (!fallback.isEmpty()) {
                    data = fallback;
                    actualSource = "derived";
                }
            }
            var latest = sectors.latestDate(actualSource, type).orElse(null);
            var fresh = SectorFreshness.of(latest, MarketTime.today());
            var hot = SectorHeat.findHottest(data, topN);
            ctx.sendJson(200, new QuantViews.SectorTrend(
                actualSource, source, type,
                latest == null ? null : latest.toString(),
                fresh.stale() || data.isEmpty(), fresh.staleDays(),
                data.stream().map(d -> new QuantViews.SectorDay(
                    d.date().toString(),
                    d.sectors().stream().limit(topN)
                        .map(s -> new QuantViews.SectorEntry(
                            s.name(), s.changePct(), s.stockCount(),
                            s.leader() != null ? s.leader() : ""))
                        .toList())).toList(),
                hot.stream().map(h -> new QuantViews.HottestSector(
                    h.name(), h.heat(), h.appearanceDays(), h.avgChangePct())).toList()));
        }
    }

    public static final class SectorAcceleration implements RouteHandler {
        private final SectorAccelerationService service;
        private final SectorPort sectors;

        @Inject
        public SectorAcceleration(SectorAccelerationService service, SectorPort sectors) {
            this.service = service;
            this.sectors = sectors;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String source = queryParam(ctx, "source", "eastmoney");
            String type = queryParam(ctx, "type", "concept");
            int days = intParam(ctx, "days", 7);
            int topN = intParam(ctx, "topN", 20);
            var data = service.analyze(source, type, days, topN);
            String actualSource = source;
            if (data.isEmpty() && !"derived".equals(source)) {
                var fallback = service.analyze("derived", type, days, topN);
                if (!fallback.isEmpty()) {
                    data = fallback;
                    actualSource = "derived";
                }
            }
            var latest = sectors.latestDate(actualSource, type).orElse(null);
            var fresh = SectorFreshness.of(latest, MarketTime.today());
            ctx.sendJson(200, new QuantViews.SectorAcceleration(
                actualSource, source, type, days,
                latest == null ? null : latest.toString(),
                fresh.stale() || data.isEmpty(), fresh.staleDays(),
                data.stream().map(e -> new QuantViews.AccelEntry(
                    e.name(), e.heat(), e.delta(), e.trend(), e.avgChange(),
                    e.consecutiveDays())).toList()));
        }
    }
}
