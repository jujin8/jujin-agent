package com.jujin.agent.command;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.local.storage.db.KlineStore;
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
        String bt = "CN:000001:value:2024-01-02";
        ledger.recordDecision("local", bt, new Decision(
            LocalDate.of(2024, 1, 2), "CN", "000001", "value", "value", "BUY", 20, 0.8),
            "backtest", "OK", 7, "test");
        ledger.backfillDecision("local", bt, 40, 0.10, 0.03, -0.01);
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
    void sourceBacktestIsSeparatedFromDiagnosis(@TempDir Path dir) {
        var stats = new LedgerStats(seed(dir));
        var r = new RefreshCalibrationCommand(stats)
            .execute(AbilityContext.local("CN"), Map.of("source", "backtest"));

        assertEquals("backtest", r.data().get("source"));
        assertEquals(1, r.data().get("usableRows"), "只能看到回测样本");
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

    @Test
    void exportBacktestIsClearlyLabelled(@TempDir Path dir) {
        var ledger = seed(dir);
        var stats = new LedgerStats(ledger);
        var backfill = new LedgerBackfill(ledger, new KlineStore(dir), List.of());
        var r = new ExportAccuracyReportCommand(stats, backfill)
            .execute(AbilityContext.local("CN"), Map.of("source", "backtest"));

        String content = String.valueOf(r.data().get("content"));
        assertTrue(content.contains("回测样本"), content);
        assertTrue(content.contains("回测样本不产生真实诊断的待回填视图"), content);
        assertFalse(content.contains("暂无待回填决策"), "回测报告不能显示真实待回填空态");
    }
}
