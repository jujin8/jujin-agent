package com.jujin.agent.command;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.db.AccountDatabases;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.port.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 校准刷新/报告导出两个只读命令：一条真实账本行，不造假数据。 */
class AccuracyCommandsTest {

    private static AttributionStore seed(Path dir) {
        var ledger = new AttributionStore(new AccountDatabases(dir));
        String id = "CN:600519:value:2024-01-02";
        ledger.recordDecision("local", id, new Decision(
            LocalDate.of(2024, 1, 2), "CN", "600519", "value", "value", "BUY", 20, 0.8),
            "diagnosis", "OK", 7, "test");
        ledger.backfillDecision("local", id, 40, 0.05, 0.01, -0.02);
        return ledger;
    }

    @Test
    void refreshCalibrationReturnsFreshSnapshot(@TempDir Path dir) {
        var stats = new LedgerStats(seed(dir));
        var r = new RefreshCalibrationCommand(stats).execute(AbilityContext.local("CN"), Map.of());

        assertEquals(ToolStatus.OK, r.status());
        assertEquals(1, r.data().get("usableRows"));
        assertFalse(((List<?>) r.data().get("calibration")).isEmpty(), r.data().toString());
        assertTrue(r.message().contains("校准已刷新"), r.message());
        assertTrue(r.toToolResult().text().contains("校准已刷新"), r.toToolResult().text());
    }

    @Test
    void exportReportContainsReadableMarkdownAndPending(@TempDir Path dir) {
        var ledger = seed(dir);
        var stats = new LedgerStats(ledger);
        var backfill = new LedgerBackfill(ledger, new KlineStore(dir), List.of());
        var r = new ExportAccuracyReportCommand(stats, backfill)
            .execute(AbilityContext.local("CN"), Map.of());

        assertEquals(ToolStatus.OK, r.status());
        String content = String.valueOf(r.data().get("content"));
        assertTrue(content.contains("# 准确率报告"), content);
        assertTrue(content.contains("策略统计"), content);
        assertTrue(content.contains("待回填"), content);
        assertEquals(content, r.toToolResult().text(), "Agent 要拿到完整正文，而不只是摘要");
        assertTrue(r.message().contains("报告已生成"), r.message());
    }
}
