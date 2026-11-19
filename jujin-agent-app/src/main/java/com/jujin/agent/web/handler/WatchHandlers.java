package com.jujin.agent.web.handler;

import com.jujin.agent.watch.WatchService;
import com.jujin.agent.web.dto.MonitorViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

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
            ctx.sendJson(200, view(watch.snapshot(accounts.id())));
        }
    }

    /**
     * `WatchService` 的快照投影 → 响应 DTO。
     *
     * <p>转换放在 web 层是刻意的：服务端仍返回自己的 Map（它同时被 TUI/agent 消费），
     * HTTP 契约的生命周期不该反向绑进服务。
     */
    private static MonitorViews.Watch view(Map<String, Object> s) {
        return new MonitorViews.Watch(
            str(s.get("sessionId")),
            num(s.get("pending")),
            Boolean.TRUE.equals(s.get("running")),
            num(s.get("reviewsToday")),
            num(s.get("maxReviewsPerDay")),
            str(s.get("lastReviewAt")),
            rows(s.get("events")),
            rows(s.get("reviews")));
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object v) {
        return v instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }
}
