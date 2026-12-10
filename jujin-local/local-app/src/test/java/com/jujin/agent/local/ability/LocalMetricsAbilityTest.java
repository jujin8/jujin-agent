package com.jujin.agent.local.ability;

import com.jujin.agent.command.CommandAuditStore;
import com.jujin.agent.llm.LlmUsageTracker;
import com.jujin.agent.market.client.ChannelPolicies;
import com.jujin.agent.market.client.HttpExecutor;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 本地观测工具：渠道压力/模型用量/命令审计都只读，且不把未上报当成 0。 */
class LocalMetricsAbilityTest {

    private static Tool tool(LocalMetricsAbility ability, String name) {
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void channelPressureShowsRulesAndBlockedHosts() throws Exception {
        var policy = new ChannelPolicies.Policy("eastmoney", "eastmoney.com",
            3, Duration.ofSeconds(10), 3, 500);
        var ability = new LocalMetricsAbility(
            () -> new LocalMetricsAbility.ChannelSnapshot(
                Map.of("eastmoney.com", policy),
                List.of(new HttpExecutor.HostStats("push2.eastmoney.com", 3, 10, 2, 1, 0, 1000))),
            () -> new LlmUsageTracker.Snapshot(0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, Map.of(), Map.of()),
            (a, o, c, s, l, off) -> new LocalMetricsAbility.AuditPage(0, List.of()));

        var r = tool(ability, "get_channel_pressure").invoke(Map.of());
        assertEquals(ToolStatus.OK, r.status());
        assertTrue(r.text().contains("push2.eastmoney.com"), r.text());
        assertTrue(r.text().contains("403 1"), r.text());
        assertTrue(r.text().contains("429 2"), r.text());
        assertEquals(Sensitivity.READ, tool(ability, "get_channel_pressure").sensitivity());
    }

    @Test
    void modelUsageReportsCacheAndRoles() throws Exception {
        var ability = new LocalMetricsAbility(
            () -> new LocalMetricsAbility.ChannelSnapshot(Map.of(), List.of()),
            () -> new LlmUsageTracker.Snapshot(5, 1000, 200, 0, 400, 100, 0,
                2, 300, 500, Map.of("deepseek-flash", 5L),
                Map.of("chat", new LlmUsageTracker.RoleUsage(5, 1000, 400, 100, 2, 300))),
            (a, o, c, s, l, off) -> new LocalMetricsAbility.AuditPage(0, List.of()));

        var r = tool(ability, "get_model_usage").invoke(Map.of());
        assertEquals(ToolStatus.OK, r.status());
        assertTrue(r.text().contains("80.0%"), r.text());
        assertTrue(r.text().contains("deepseek-flash"), r.text());
        assertTrue(r.text().contains("chat"), r.text());
    }

    @Test
    void commandAuditShowsRowsAndPagination() throws Exception {
        var entry = new CommandAuditStore.Entry("aud-1", "ledger_backfill", "TUI", "k1",
            "OK", "回填完成", null, Map.of(), Instant.parse("2026-12-09T01:00:00Z"));
        var ability = new LocalMetricsAbility(
            () -> new LocalMetricsAbility.ChannelSnapshot(Map.of(), List.of()),
            () -> new LlmUsageTracker.Snapshot(0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, Map.of(), Map.of()),
            (a, o, c, s, l, off) -> new LocalMetricsAbility.AuditPage(3, List.of(entry)));

        var r = tool(ability, "get_command_audit").invoke(Map.of("limit", 20, "offset", 0));
        assertEquals(ToolStatus.OK, r.status());
        assertTrue(r.text().contains("ledger_backfill"), r.text());
        assertTrue(r.text().contains("TUI"), r.text());
        assertTrue(r.text().contains("还有 2 条"), r.text());
    }

    @Test
    void commandAuditRejectsUnknownFilters() throws Exception {
        var ability = new LocalMetricsAbility(
            () -> new LocalMetricsAbility.ChannelSnapshot(Map.of(), List.of()),
            () -> new LlmUsageTracker.Snapshot(0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, Map.of(), Map.of()),
            (a, o, c, s, l, off) -> new LocalMetricsAbility.AuditPage(0, List.of()));

        assertEquals(ToolStatus.FAILED,
            tool(ability, "get_command_audit").invoke(Map.of("origin", "CRON")).status());
        assertEquals(ToolStatus.FAILED,
            tool(ability, "get_command_audit").invoke(Map.of("status", "SOMETIMES")).status());
    }
}
