package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 过期证据告警 —— 从 {@link TurnExecution} 抽出。
 *
 * <p>只在台账里第一次见到某个 evidenceId 时告警，避免每个追问都重复刷同一条；
 * 这里不展开原文，只上报摘要级元数据（evidenceId/tool/freshness/ttl/age）。
 * 告警是旁路：写事件失败只记 debug，绝不能让对话失败。
 */
final class TurnFreshnessAlerts {

    private static final Logger LOG = LoggerFactory.getLogger(TurnFreshnessAlerts.class);

    /** 已告警的过期证据（account|session|evidenceId）。 */
    private final Set<String> alerted = ConcurrentHashMap.newKeySet();

    void emit(String accountId, String sessionId, ToolLedger ledger,
              AbilityContext.EventSink events) {
        if (ledger == null || ledger.isEmpty()) return;
        long now = System.currentTimeMillis();
        var stale = new ArrayList<Map<String, Object>>();
        int staleRealtime = 0;
        for (var e : ledger.entries()) {
            long age = e.at() <= 0 ? 0 : Math.max(0, (now - e.at()) / 1000);
            if (!e.freshness().expiredAfter(age)) continue;
            String key = accountId + "|" + sessionId + "|" + e.evidenceId();
            if (!alerted.add(key)) continue;
            if (e.freshness() == ToolFreshness.REALTIME) staleRealtime++;
            var row = new LinkedHashMap<String, Object>();
            row.put("evidenceId", e.evidenceId());
            row.put("tool", e.toolName());
            row.put("freshness", e.freshness().name());
            row.put("ttl", e.freshness().ttlLabel());
            row.put("ageSeconds", age);
            row.put("state", "STALE");
            stale.add(row);
        }
        if (stale.isEmpty()) return;

        LOG.warn("[tool-ledger] 过期证据需要刷新 session={} count={} realtime={} ids={}",
            sessionId, stale.size(), staleRealtime,
            stale.stream().map(m -> m.get("evidenceId")).toList());
        var data = new LinkedHashMap<String, Object>();
        data.put("severity", "warn");
        data.put("action", "refresh_required");
        data.put("count", stale.size());
        data.put("realtime", staleRealtime);
        data.put("entries", stale);
        try {
            events.accept(SessionEventType.TOOL_FRESHNESS_ALERT.type(), data);
        } catch (RuntimeException e) {
            // 监控/事件是旁路：告警失败不能让对话失败
            LOG.debug("[tool-ledger] 时效告警事件写入失败: {}", e.getMessage());
        }
    }
}
