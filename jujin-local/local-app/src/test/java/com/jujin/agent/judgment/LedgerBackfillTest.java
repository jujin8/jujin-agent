package com.jujin.agent.judgment;

import com.jujin.agent.storage.port.Decision;

import com.jujin.agent.storage.model.KlinePeriod;

import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回填的**四种结局** —— 每条都对应一个会污染统计的错误做法。
 *
 * <ol>
 *   <li>未到期 → 不动（早填会拿到不完整区间，指标是错的）</li>
 *   <li>有数据 → 算收益/超额/MAE</li>
 *   <li>数据不足 → 写 null（**绝不写 0**，0 会被统计读成"持平"）</li>
 *   <li>重跑 → 覆盖同一行（口径修正后允许重算，不许堆重复行）</li>
 * </ol>
 */
class LedgerBackfillTest {

    private static final LocalDate AS_OF = LocalDate.of(2024, 1, 2);

    private static Database sqlite(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    /** 造 N 个连续交易日（跳过周末）的收盘价序列。 */
    private static void seedKline(KlineStore store, String code, Market market,
                                  LocalDate start, double[] closes) {
        var bars = new ArrayList<KlineStore.Bar>();
        LocalDate d = start;
        for (double c : closes) {
            while (d.getDayOfWeek().getValue() >= 6) d = d.plusDays(1);   // 跳过周末
            bars.add(new KlineStore.Bar(d,
                BigDecimal.valueOf(c), BigDecimal.valueOf(c), BigDecimal.valueOf(c),
                BigDecimal.valueOf(c), 1000L, BigDecimal.valueOf(c * 1000)));
            d = d.plusDays(1);
        }
        store.upsert(bars, code, market, KlinePeriod.DAILY);
    }

    private static void seedIndex(KlineStore store, String code, Market market,
                                  LocalDate start, double[] closes) {
        var bars = new ArrayList<KlineStore.Bar>();
        LocalDate d = start;
        for (double c : closes) {
            while (d.getDayOfWeek().getValue() >= 6) d = d.plusDays(1);
            bars.add(new KlineStore.Bar(d,
                BigDecimal.valueOf(c), BigDecimal.valueOf(c), BigDecimal.valueOf(c),
                BigDecimal.valueOf(c), 1000L, BigDecimal.valueOf(c * 1000)));
            d = d.plusDays(1);
        }
        store.upsertIndex(bars, code, market, KlinePeriod.DAILY);
    }

    private static StrategyPlugin momentum() {
        return new com.jujin.agent.quant.strategy.MomentumPlugin();
    }

    private static LedgerBackfill backfill(AttributionStore ledger, KlineStore klines) {
        return new LedgerBackfill(ledger, klines, List.<com.jujin.agent.quant.contract.StrategyMetadata>of(momentum()));
    }

    private static void recordDecision(AttributionStore ledger, String ticker, String strategy) {
        ledger.recordDecision("local", "CN:" + ticker + ":" + strategy + ":" + AS_OF,
            new Decision(AS_OF, "CN", ticker, strategy, strategy, "BUY", 30, 0.8));
    }

    /** 有数据：收益/超额/MAE 都要算出来。 */
    @Test
    void fillsWhenDataIsAvailable(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);

            double[] stock = new double[60];
            for (int i = 0; i < 60; i++) stock[i] = 100 + i * 0.5;      // 稳步上涨
            seedKline(klines, "600519", Market.CN, AS_OF, stock);

            double[] bench = new double[60];
            for (int i = 0; i < 60; i++) bench[i] = 1000 + i * 1.0;     // 基准也涨
            seedIndex(klines, momentum().benchmarkCode(), Market.CN, AS_OF, bench);

            recordDecision(ledger, "600519", "momentum");

            var summary = backfill(ledger, klines).run("local", LocalDate.of(2024, 6, 1));

            assertEquals(1, summary.filled(), "应回填成功");
            assertEquals(0, summary.skippedNoData());
            assertEquals(1, ledger.backfilledCount("local"));
        } finally {
            db.close();
        }
    }

    /** 未到期：一条都不动 —— 早填拿到的是不完整区间。 */
    @Test
    void doesNotFillBeforeMaturity(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);
            recordDecision(ledger, "600519", "momentum");

            // momentum 建议持仓 40 交易日 ≈ 58 自然日；这里只过 5 天
            var summary = backfill(ledger, klines).run("local", AS_OF.plusDays(5));

            assertEquals(0, summary.filled());
            assertTrue(summary.skippedNotMature() >= 1, "应判为未到期");
            assertEquals(0, ledger.backfilledCount("local"), "未到期不得写入");
        } finally {
            db.close();
        }
    }

    /** 数据不足：写 null，**不写 0**。 */
    @Test
    void missingDataWritesNullNotZero(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);
            recordDecision(ledger, "000001", "momentum");   // 没有任何 K 线

            var summary = backfill(ledger, klines).run("local", LocalDate.of(2024, 6, 1));

            assertEquals(0, summary.filled());
            assertEquals(1, summary.skippedNoData());
            // 已"回填过"（写了 null），不会被反复重扫
            assertEquals(1, ledger.backfilledCount("local"), "空数据也要落 backfilled_at，避免天天重扫");

            var pending = ledger.pendingBackfill("local", LocalDate.of(2030, 1, 1), 10);
            assertTrue(pending.isEmpty(), "不应留在待回填队列里");
        } finally {
            db.close();
        }
    }

    /** 重跑幂等：同一条不会变成两行。 */
    @Test
    void rerunOverwritesSameRow(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);
            double[] stock = new double[60];
            for (int i = 0; i < 60; i++) stock[i] = 100 + i;
            seedKline(klines, "600519", Market.CN, AS_OF, stock);
            recordDecision(ledger, "600519", "momentum");

            var bf = backfill(ledger, klines);
            bf.run("local", LocalDate.of(2024, 6, 1));
            bf.run("local", LocalDate.of(2024, 6, 1));

            assertEquals(1, ledger.decisionCount("local"), "账本只有一条决策");
            assertEquals(1, ledger.backfilledCount("local"), "回填不会堆重复行");
        } finally {
            db.close();
        }
    }

    /** 未知策略/空 strategy → 用默认 horizon，不因查不到而跳过。 */
    @Test
    void unknownStrategyFallsBackToDefaultHorizon(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);
            ledger.recordDecision("local", "CN:600519:weird:2024-01-02",
                new Decision(AS_OF, "CN", "600519", "weird", "weird", "BUY", 10, 0.5));

            double[] stock = new double[60];
            for (int i = 0; i < 60; i++) stock[i] = 100;
            seedKline(klines, "600519", Market.CN, AS_OF, stock);

            var summary = backfill(ledger, klines).run("local", LocalDate.of(2024, 6, 1));
            assertEquals(1, summary.filled(), "未知策略应回落默认 horizon 而不是跳过");
        } finally {
            db.close();
        }
    }
    /** 待回填视图：到期日与 maturity 与回填同一口径。 */
    @Test
    void pendingViewShowsDueDateAndMaturity(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var ledger = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            var klines = new KlineStore(homeDir);
            recordDecision(ledger, "600519", "momentum");
            var bf = backfill(ledger, klines);

            var waiting = bf.pendingView("local", AS_OF.plusDays(5), 10);
            assertEquals(1, waiting.size());
            assertEquals("WAITING", waiting.get(0).maturity());
            assertEquals(40, waiting.get(0).horizonDays());
            assertTrue(waiting.get(0).daysUntilDue() > 0);

            var due = bf.pendingView("local", AS_OF.plusDays(60), 10);
            assertEquals("DUE", due.get(0).maturity());
            assertTrue(due.get(0).daysUntilDue() <= 0);
        } finally {
            db.close();
        }
    }

}
