package com.jujin.agent.analysis.event;

import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回测 → 决策账本。
 *
 * <p>三条必须成立：只记**有方向**的判断（HOLD 不记）；来源标 {@code backtest}
 * （不能混进 PM 的置信度校准）；同一轮重跑不堆重复行。
 */
class BacktestLedgerWriterTest {

    private static final String ACC = "local";

    private static Order enter(String code) {
        return new Order.Enter(code, "测试", EntryMode.FULL, 0, 10.0, "score>=80");
    }

    private static Order exit(String code) {
        return new Order.Exit(code, ExitReason.STOP_LOSS, "破位");
    }

    @Test
    void recordsDirectionalOrdersOnly(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);
        var day = LocalDate.of(2026, 3, 2);

        writer.onStarted("run-1", "value");
        writer.onOrdersExecuted(ACC, "run-1", day, List.of(enter("600519"), exit("000858")));

        var rows = store.recentDecisions(ACC, null, "backtest", 50);
        assertEquals(2, rows.size(), rows.toString());
        assertEquals("BUY", rows.stream().filter(r -> r.ticker().equals("600519"))
            .findFirst().orElseThrow().decision());
        assertEquals("SELL", rows.stream().filter(r -> r.ticker().equals("000858"))
            .findFirst().orElseThrow().decision());
        assertTrue(rows.stream().allMatch(r -> r.confidence() == null),
            "回测判断没有自评置信度 —— 硬塞一个会给校准埋雷");
        assertTrue(rows.stream().allMatch(r -> "value".equals(r.style())), "风格应是策略 id");
    }

    /** PM 校准默认只看真实诊断，回测行不能混进去。 */
    @Test
    void backtestRowsDoNotPolluteDiagnosisView(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);

        writer.onStarted("run-1", "value");
        writer.onOrdersExecuted(ACC, "run-1", LocalDate.of(2026, 3, 2), List.of(enter("600519")));

        assertTrue(store.recentDecisions(ACC, null, "diagnosis", 50).isEmpty(), "默认视图不该看到回测行");
        assertEquals(1, store.recentDecisions(ACC, null, "backtest", 50).size());
    }

    /** 重跑同一轮：同一天同一票不堆重复行（幂等）。 */
    @Test
    void rerunIsIdempotent(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var day = LocalDate.of(2026, 3, 2);

        for (int i = 0; i < 3; i++) {
            var writer = new BacktestLedgerWriter(store);
            writer.onStarted("run-1", "value");
            writer.onOrdersExecuted(ACC, "run-1", day, List.of(enter("600519")));
        }

        assertEquals(1, store.recentDecisions(ACC, null, "backtest", 50).size(),
            "幂等口径：同一 diagnosisId 重跑应覆盖而不是堆行");
    }

    /** 加仓算 BUY、减仓算 SELL（方向要跟着动作走）。 */
    @Test
    void adjustMapsToDirection(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);

        writer.onStarted("run-1", "garp");
        writer.onOrdersExecuted(ACC, "run-1", LocalDate.of(2026, 3, 2), List.of(
            new Order.Adjust("600519", AdjustType.ADD, 0.1, "加"),
            new Order.Adjust("000858", AdjustType.REDUCE, 0.2, "减")));

        var rows = store.recentDecisions(ACC, null, "backtest", 50);
        assertEquals("BUY", rows.stream().filter(r -> r.ticker().equals("600519"))
            .findFirst().orElseThrow().decision());
        assertEquals("SELL", rows.stream().filter(r -> r.ticker().equals("000858"))
            .findFirst().orElseThrow().decision());
    }

    /** 选股分数 → confidence（0–100 归一化到 0–1）；缺失就 null，绝不补假值。 */
    @Test
    void scoreBecomesConfidence(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);
        var day = LocalDate.of(2026, 3, 2);

        writer.onStarted("run-1", "momentum");
        writer.onOrdersExecuted(ACC, "run-1", day, List.of(enter("600519")),
            Map.of("600519", 78.5));

        var row = store.recentDecisions(ACC, null, "backtest", 50).get(0);
        assertEquals(0.785, row.confidence(), 1e-9, "78.5 分应落成 0.785 的置信度");
    }

    @Test
    void missingScoreLeavesConfidenceNull(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);

        writer.onStarted("run-1", "momentum");
        writer.onOrdersExecuted(ACC, "run-1", LocalDate.of(2026, 3, 2),
            List.of(enter("600519")), Map.of());

        assertNull(store.recentDecisions(ACC, null, "backtest", 50).get(0).confidence(),
            "没有分数就写 null —— 补 0.5 会让校准曲线凭空多出一档");
    }

    @Test
    void emptyOrdersWriteNothing(@TempDir Path dir) {
        var store = new AttributionStore(new AccountDatabases(dir));
        var writer = new BacktestLedgerWriter(store);

        writer.onStarted("run-1", "value");
        writer.onOrdersExecuted(ACC, "run-1", LocalDate.of(2026, 3, 2), List.of());

        assertTrue(store.recentDecisions(ACC, null, "backtest", 50).isEmpty());
        assertEquals(0, writer.written("run-1"));
    }
}
