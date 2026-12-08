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
    public com.jujin.agent.http.dto.MetricsViews.ToolFreshnessReport report(String accountId) {
        return report(accountId, System.currentTimeMillis());
    }

    /** 可注入时钟的版本（测试用）。 */
    public com.jujin.agent.http.dto.MetricsViews.ToolFreshnessReport report(String accountId, long now) {
        var rows = new ArrayList<com.jujin.agent.http.dto.MetricsViews.SessionFreshness>();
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

            var staleEntries = stale.stream()
                .sorted(Comparator.comparing(
                        (ToolLedger.Entry e) -> e.freshness() == ToolFreshness.REALTIME ? 0 : 1)
                    .thenComparingLong(ToolLedger.Entry::at))
                .limit(MAX_ENTRIES)
                .map(e -> entry(e, now))
                .toList();

            rows.add(new com.jujin.agent.http.dto.MetricsViews.SessionFreshness(
                meta.sessionId(),
                meta.title() == null || meta.title().isBlank() ? meta.sessionId() : meta.title(),
                status, stale.size(), sessionRealtime, alerts,
                sessionLastAlert > 0 ? sessionLastAlert : null,
                sessionLastAlert > 0 ? Math.max(0, now - sessionLastAlert) : null,
                staleEntries));
        }

        rows.sort(Comparator
            .comparingInt((com.jujin.agent.http.dto.MetricsViews.SessionFreshness r) ->
                statusRank(r.status()))
            .thenComparingLong(r -> r.lastAlertAt() == null ? Long.MAX_VALUE : -r.lastAlertAt()));

        var summary = new com.jujin.agent.http.dto.MetricsViews.FreshnessSummary(
            rows.size(), healthy, warning, critical, staleEvidence, staleRealtime, totalAlerts,
            lastAlertAt > 0 ? lastAlertAt : null);

        return new com.jujin.agent.http.dto.MetricsViews.ToolFreshnessReport(
            Instant.ofEpochMilli(now).toString(), accountId, summary, rows);
    }

    private static com.jujin.agent.http.dto.MetricsViews.StaleEntry entry(
            ToolLedger.Entry e, long now) {
        long age = ToolLedger.ageSeconds(e, now);
        return new com.jujin.agent.http.dto.MetricsViews.StaleEntry(
            e.evidenceId(), e.toolName(), e.freshness().name(), e.freshness().ttlLabel(),
            age, "STALE");
    }

    private static int statusRank(String status) {
        return switch (status) {
            case "critical" -> 0;
            case "warning" -> 1;
            default -> 2;
        };
    }
}
