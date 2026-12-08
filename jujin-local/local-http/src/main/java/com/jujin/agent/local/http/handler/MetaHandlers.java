package com.jujin.agent.local.http.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Unauthenticated host discovery for Web/TUI/App clients. */
public final class MetaHandlers {

    private MetaHandlers() {}

    public static final class Meta implements RouteHandler {
        @Override public void handle(HttpExchange ctx) throws Exception {
            var auth = new LinkedHashMap<String, Object>();
            auth.put("mode", "none");

            var sse = new LinkedHashMap<String, Object>();
            sse.put("events", "/api/sessions/{id}/events");
            sse.put("auth", "none");

            var limits = new LinkedHashMap<String, Object>();
            limits.put("maxDiagnosisCodes", 5);

            var server = new LinkedHashMap<String, Object>();
            server.put("version", "0.1.12");

            var out = new LinkedHashMap<String, Object>();
            out.put("schemaVersion", 1);
            out.put("host", "local");
            out.put("apiBase", "/api");
            out.put("auth", auth);
            out.put("sse", sse);
            out.put("capabilities", List.of(
                "chat", "diagnosis", "backtest", "batch", "quant", "data",
                "data_backfill", "setup", "reports", "sectors", "watchlist",
                "portfolio", "portfolio_trade", "scheduler", "memory", "profile",
                "metrics", "content_index", "site_recipes"));
            out.put("limits", limits);
            out.put("server", server);
            ctx.sendJson(200, out);
        }
    }
}
