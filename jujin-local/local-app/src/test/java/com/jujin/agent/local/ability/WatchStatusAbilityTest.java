package com.jujin.agent.local.ability;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 盯盘状态工具：只读快照要能用于对话，且不把事件说成结论。 */
class WatchStatusAbilityTest {

    private static Tool tool(WatchStatusAbility.SnapshotSource source) {
        return new WatchStatusAbility(source)
            .toolsFor(AbilityContext.local("CN")).get(0);
    }

    @Test
    void formatsPendingEventsAndReviews() throws Exception {
        var result = tool(account -> Map.of(
            "pending", 2,
            "running", true,
            "reviewsToday", 1,
            "maxReviewsPerDay", 20,
            "lastReviewAt", "2026-12-08T10:30:00Z",
            "events", List.of(Map.of(
                "observedAt", "2026-12-08T10:20:00Z",
                "kind", "price_alert",
                "code", "300750",
                "name", "宁德时代",
                "source", "watch",
                "summary", "价格跌破观察位")),
            "reviews", List.of(Map.of(
                "reviewedAt", "2026-12-08T10:25:00Z",
                "ok", true,
                "text", "已复核，属于正常波动"))))
            .invoke(Map.of());

        assertEquals(ToolStatus.OK, result.status());
        String text = result.text();
        assertTrue(text.contains("待复核 2"), text);
        assertTrue(text.contains("复核中 是"), text);
        assertTrue(text.contains("宁德时代"), text);
        assertTrue(text.contains("已复核"), text);
        assertTrue(text.contains("线索，不是结论"), text);
    }

    @Test
    void emptySnapshotIsOkAndExplicit() throws Exception {
        var result = tool(account -> Map.of(
            "pending", 0, "running", false, "reviewsToday", 0,
            "maxReviewsPerDay", 20, "lastReviewAt", "",
            "events", List.of(), "reviews", List.of()))
            .invoke(Map.of());

        assertEquals(ToolStatus.OK, result.status());
        assertTrue(result.text().contains("暂无"), result.text());
        assertTrue(result.text().contains("复核中 否"), result.text());
    }

    @Test
    void unavailableSnapshotFails() throws Exception {
        var result = tool(account -> null).invoke(Map.of());
        assertEquals(ToolStatus.FAILED, result.status());
        assertTrue(result.text().contains("不可用"), result.text());
    }
}
