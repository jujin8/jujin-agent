package com.jujin.agent.http.handlers.market;

import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.storage.Market;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.http.support.ApiException;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.util.*;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.marketParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

/**
 * 行情域 HTTP handlers — 告警 + 自选（原 MarketHandlers 中告警/自选段；行情查询迁
 * {@code MarketQuoteHandlers}，数据采集/后台管理迁 {@code MarketDataHandlers}）。
 */
public final class MarketHandlers {

    private MarketHandlers() {}


    // ── Alerts ──────────────────────────────────────────────

    public static final class AlertsList implements RouteHandler {
        private final AlertService alerts;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public AlertsList(@Inject AlertService alerts,
                          @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.alerts = alerts; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception { ctx.sendJson(200, alerts.list(requestAccounts.id())); }
    }

    public static final class AlertsAdd implements RouteHandler {
        private final AlertService alerts;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public AlertsAdd(@Inject AlertService alerts,
                         @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.alerts = alerts; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String target = queryParam(ctx, "target");
            String dir = queryParam(ctx, "direction");
            if (code == null || target == null) {
                throw badRequest("缺少 code/target 参数");
            }
            BigDecimal targetPrice;
            try {
                targetPrice = new BigDecimal(target);
            } catch (NumberFormatException e) {
                throw badRequest("target 不是合法数字: " + target);
            }
            if (targetPrice.signum() <= 0) {
                throw badRequest("target 必须大于 0");
            }
            String direction = dir == null ? "above" : dir.strip();
            if (!"above".equals(direction) && !"below".equals(direction)) {
                throw badRequest("direction 必须是 above 或 below");
            }
            alerts.add(requestAccounts.id(), code, code, targetPrice, direction);
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.AlertAdded(code, target));
        }
    }

    public static final class AlertsRemove implements RouteHandler {
        private final AlertService alerts;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public AlertsRemove(@Inject AlertService alerts,
                            @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.alerts = alerts; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code != null) alerts.remove(requestAccounts.id(), code);
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.AlertRemoved(
                code != null ? code : "all"));
        }
    }

    // ── Watchlist ───────────────────────────────────────────

    public static final class WatchlistGet implements RouteHandler {
        private final WatchlistPort wl;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public WatchlistGet(@Inject WatchlistPort wl,
                            @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.wl = wl; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.WatchlistView(
                m.name(), java.util.List.copyOf(wl.load(requestAccounts.id(), m))));
        }
    }

    public static final class WatchlistSave implements RouteHandler {
        private final WatchlistPort wl;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public WatchlistSave(@Inject WatchlistPort wl,
                             @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.wl = wl; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            String raw = queryParam(ctx, "stocks");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 stocks 参数");
            }
            wl.save(requestAccounts.id(), m, new LinkedHashSet<>(Arrays.asList(raw.split(","))));
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.WatchlistSaved(
                raw.split(",").length));
        }
    }
}
