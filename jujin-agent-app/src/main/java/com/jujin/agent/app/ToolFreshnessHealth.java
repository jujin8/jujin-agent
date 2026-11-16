package com.jujin.agent.app;

import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话级工具证据健康指标。
 *
 * <p>从会话事件流聚合，不另存一份监控状态：`tool_ledger` 给出当前证据，
 * `tool_freshness_alert` 给出历史告警。这样监控面板看到的就是事件流的派生视图，
 * 不会出现“面板和真实会话不一致”的第二真相。
 */
public final class ToolFreshnessHealth {

    private static final int MAX_ENTRIES = 5;

    private final SessionStorePort sessions;

    @Inject
    public ToolFreshnessHealth(SessionStorePort sessions) {
        this.sessions = sessions;
    }

    /** 当前账户下全部会话的健康报告。 */
    public Map<String, Object> report(String accountId) {
        return report(accountId, System.currentTimeMillis());
    }

    /** 可注入时钟的版本（测试用）。 */
    public Map<String, Object> report(String accountId, long now) {
        var rows = new ArrayList<Map<String, Object>>();
        int healthy = 0, warning = 0, critical = 0;
        int staleEvidence = 0, staleRealtime = 0, totalAlerts = 0;
        long lastAlertAt = 0;

        for (SessionStore.Meta meta : sessions.sessions(accountId)) {
            var events = sessions.events(accountId, meta.sessionId());
            var ledger = ToolLedger.fromEvents(events);
            var stale = new ArrayList<ToolLedger.Entry>();
            int sessionRealtime = 0;
            for (var e : ledger.entries()) {
                long age = ToolLedger.ageSeconds(e, now);
                if (!e.freshness().expiredAfter(age)) continue;
                stale.add(e);
                if (e.freshness() == ToolFreshness.REALTIME) sessionRealtime++;
            }

            int alerts = 0;
            long sessionLastAlert = 0;
            for (var e : events) {
                if (!SessionEventType.TOOL_FRESHNESS_ALERT.type().equals(e.type())) continue;
                alerts++;
                sessionLastAlert = Math.max(sessionLastAlert, e.at());
            }

            String status = sessionRealtime > 0 ? "critical"
                : !stale.isEmpty() ? "warning" : "healthy";
            switch (status) {
                case "critical" -> critical++;
                case "warning" -> warning++;
                default -> healthy++;
            }
            staleEvidence += stale.size();
            staleRealtime += sessionRealtime;
            totalAlerts += alerts;
            lastAlertAt = Math.max(lastAlertAt, sessionLastAlert);

            var row = new LinkedHashMap<String, Object>();
            row.put("sessionId", meta.sessionId());
            row.put("title", meta.title() == null || meta.title().isBlank()
                ? meta.sessionId() : meta.title());
            row.put("status", status);
            row.put("staleEvidence", stale.size());
            row.put("staleRealtime", sessionRealtime);
            row.put("alerts", alerts);
            row.put("lastAlertAt", sessionLastAlert > 0 ? sessionLastAlert : null);
            row.put("lastAlertAgeMs", sessionLastAlert > 0
                ? Math.max(0, now - sessionLastAlert) : null);
            row.put("staleEntries", stale.stream()
                .sorted(Comparator.comparing((ToolLedger.Entry e) -> e.freshness() == ToolFreshness.REALTIME ? 0 : 1)
                    .thenComparingLong(e -> e.at()))
                .limit(MAX_ENTRIES)
                .map(e -> entry(e, now))
                .toList());
            rows.add(row);
        }

        rows.sort(Comparator
            .comparingInt((Map<String, Object> r) -> statusRank(String.valueOf(r.get("status"))))
            .thenComparingLong(r -> {
                Object v = r.get("lastAlertAt");
                return v instanceof Number n ? -n.longValue() : Long.MAX_VALUE;
            }));

        var summary = new LinkedHashMap<String, Object>();
        summary.put("sessions", rows.size());
        summary.put("healthy", healthy);
        summary.put("warning", warning);
        summary.put("critical", critical);
        summary.put("staleEvidence", staleEvidence);
        summary.put("staleRealtime", staleRealtime);
        summary.put("alerts", totalAlerts);
        summary.put("lastAlertAt", lastAlertAt > 0 ? lastAlertAt : null);

        var out = new LinkedHashMap<String, Object>();
        out.put("checkedAt", Instant.ofEpochMilli(now).toString());
        out.put("accountId", accountId);
        out.put("summary", summary);
        out.put("sessions", rows);
        return out;
    }

    private static Map<String, Object> entry(ToolLedger.Entry e, long now) {
        long age = ToolLedger.ageSeconds(e, now);
        var m = new LinkedHashMap<String, Object>();
        m.put("evidenceId", e.evidenceId());
        m.put("tool", e.toolName());
        m.put("freshness", e.freshness().name());
        m.put("ttl", e.freshness().ttlLabel());
        m.put("ageSeconds", age);
        m.put("state", "STALE");
        return m;
    }

    private static int statusRank(String status) {
        return switch (status) {
            case "critical" -> 0;
            case "warning" -> 1;
            default -> 2;
        };
    }
}
