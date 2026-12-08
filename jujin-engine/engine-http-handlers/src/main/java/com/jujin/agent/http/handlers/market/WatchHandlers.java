package com.jujin.agent.http.handlers.market;

import com.jujin.agent.watch.WatchService;
import com.jujin.agent.http.dto.MonitorViews;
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
        private final com.jujin.agent.http.support.RequestAccounts accounts;

        @Inject
        public Status(WatchService watch,
                      com.jujin.agent.http.support.RequestAccounts accounts) {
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
            rows(s.get("events")).stream().map(WatchHandlers::event).toList(),
            rows(s.get("reviews")).stream().map(WatchHandlers::review).toList());
    }

    private static MonitorViews.WatchEvent event(Map<String, Object> m) {
        return new MonitorViews.WatchEvent(
            str(m.get("eventId")), str(m.get("kind")), str(m.get("code")),
            str(m.get("name")), str(m.get("market")), str(m.get("source")),
            str(m.get("observedAt")), str(m.get("summary")), facts(m.get("facts")));
    }

    private static MonitorViews.WatchReview review(Map<String, Object> m) {
        return new MonitorViews.WatchReview(
            stringList(m.get("eventIds")),
            Boolean.TRUE.equals(m.get("ok")),
            str(m.get("text")),
            m.get("error") == null ? null : String.valueOf(m.get("error")),
            m.get("turnId") == null ? null : String.valueOf(m.get("turnId")),
            longNum(m.get("startedAt")), longNum(m.get("finishedAt")), str(m.get("reviewedAt")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> facts(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<String> stringList(Object v) {
        return v instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static long longNum(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object v) {
        return v instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }
}
