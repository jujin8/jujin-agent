package com.jujin.agent.web.handler;

import com.jujin.agent.watch.WatchService;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

/** 事件盯盘状态 —— `GET /api/watch`：最近事件、待复核数、今日复核次数。 */
public final class WatchHandlers {

    private WatchHandlers() {}

    public static final class Status implements RouteHandler {
        private final WatchService watch;
        private final com.jujin.agent.web.support.RequestAccounts accounts;

        @Inject
        public Status(WatchService watch,
                      com.jujin.agent.web.support.RequestAccounts accounts) {
            this.watch = watch;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, watch.snapshot(accounts.id()));
        }
    }
}
