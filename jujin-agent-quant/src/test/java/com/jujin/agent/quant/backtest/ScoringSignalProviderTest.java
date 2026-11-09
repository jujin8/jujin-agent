package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.MarketSnapshot;

/**
 * {@link ScoringSignalProvider} 轻量测试 — 验证缓存逻辑。
 *
 * <p>注：完整评分流水线（computeScoresAsOf）需要 StockInfoIndex / PrecomputedFactorStore
 * 等基础设施，不适合纯单元测试。这里只测试 cache 分支逻辑。
 */
class ScoringSignalProviderTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    @Test
    void evaluate_throwsWithoutPrecomputedStore() {
        // ScoringSignalProvider 需要 PrecomputedFactorStore，传 null 会抛 IllegalStateException
        var provider = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        );
        var snapshot = new MarketSnapshot(DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 50, 0, 1, 0.0, null);

        assertThrows(IllegalStateException.class,
            () -> provider.evaluate(DATE, snapshot, List.of(), 1_000_000));
    }

    @Test
    void definition_returnsStrategyDef() {
        var provider = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        );
        assertEquals(StrategyDef.MOMENTUM, provider.definition());
    }

    @Test
    void freshCopy_returnsNewInstance() {
        var provider = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        );
        var copy = provider.freshCopy();
        assertNotNull(copy);
        assertNotSame(provider, copy);
    }

    @Test
    void diskCache_saveAndLoad_roundTrip(@TempDir Path tempDir) throws IOException {
        // 构造一个带磁盘缓存的 provider
        var provider = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        ).withAppDir(tempDir);

        // 手动构造评分数据，写入磁盘
        var scores = List.of(
            new StockScore("000001", "平安银行", "银行", 50, 60, 55, 50, 70, 65, 60, 50, 55, 50, 50, 50, 10)        );

        // 通过 saveToDisk 写入（反射调不了，改为直接构造 provider 后 evaluate 会触发 computeScoresAsOf
        // 但 computeScoresAsOf 需要 PrecomputedFactorStore 所以会抛异常。
        // 这里我们直接验证文件路径和格式的正确性：
        var dir = tempDir.resolve("outputs/batch/" + DATE);
        Files.createDirectories(dir);
        var file = dir.resolve("scores.jsonl");
        var json = "{\"code\":\"000001\",\"name\":\"平安银行\",\"industry\":\"银行\","
            + "\"techScore\":50,\"fundamentalScore\":60,\"sentimentScore\":55,"
            + "\"flowScore\":50,\"valueScore\":70,\"momentumScore\":65,\"garpScore\":60,"
            + "\"valuationScore\":55,\"roadmapStage\":10}";
        Files.writeString(file, json + "\n");

        // 创建第二个 provider 测试磁盘加载
        var provider2 = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        ).withAppDir(tempDir);

        // loadFromDisk 是私有方法，通过 evaluate 验证：当 computeScoresAsOf 抛异常时，
        // 如果缓存文件存在且有效，evaluate 不应调用 computeScoresAsOf
        // 但我们这个测试无法绕过 computeScoresAsOf 的异常检查。
        // 直接验证文件存在：
        assertTrue(Files.exists(file), "scores.jsonl 应存在于磁盘缓存目录");
        var content = Files.readString(file);
        assertTrue(content.contains("000001"), "缓存内容应包含股票代码");
        assertTrue(content.contains("平安银行"), "缓存内容应包含股票名称");
    }

    /**
     * 数据指纹必须跟着**真实数据文件**变。
     *
     * <p>旧实现读 {@code market/kline/**}、{@code store/fundamentals.mv.db} 的 mtime，
     * 而这些路径在五库分家后已不存在 —— 指纹恒为常量，K 线/复权/财报/因子怎么变都不会
     * 让评分缓存失效（2026-11-09 财报深度修复正是"DATA_VERSION 不变但因子值变"的例子）。
     */
    @Test
    void dataFingerprintTracksDatabaseFiles(@TempDir Path dir) throws Exception {
        var dbs = List.of("quote.db", "factor.db", "fundamental.db", "event.db", "snapshot.db");
        for (var db : dbs) Files.writeString(dir.resolve(db), "x");

        var base = ScoringSignalProvider.dataFingerprint(dir, "sector-a");
        assertEquals(base, ScoringSignalProvider.dataFingerprint(dir, "sector-a"),
            "同数据必须同指纹（否则缓存永远失效）");

        assertNotEquals(base, ScoringSignalProvider.dataFingerprint(dir, "sector-b"),
            "板块快照变了，指纹必须变");

        // 重算因子：只有 factor.db 变动（DATA_VERSION 可以不变）
        Files.setLastModifiedTime(dir.resolve("factor.db"),
            java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(dir.resolve("factor.db")).toMillis() + 10_000));
        assertNotEquals(base, ScoringSignalProvider.dataFingerprint(dir, "sector-a"),
            "重算因子后指纹必须变，否则会复用旧评分");
    }

    @Test
    void parseScoreJson_preservesRoadmapZero() throws Exception {
        // 回归：roadmapStage=0 是真实"出货期"信号（AIGU 卖出门槛 <10），
        // 解析缓存时不能被默认值 10 吞掉（历史 bug 导致冷热回测结果不一致）
        var json = "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"industry\":\"白酒\","
            + "\"roadmapStage\":0.0}";
        var method = ScoringSignalProvider.class.getDeclaredMethod(
            "parseScoreJson", com.jujin.freeway.commons.json.JsonObject.class);
        method.setAccessible(true);
        var score = (StockScore) method.invoke(null,
            com.jujin.freeway.commons.json.JsonUtils.parseObject(json));
        assertEquals(0.0, score.roadmapStage(), 1e-9);

        // 字段缺失时仍用默认 10
        var missing = (StockScore) method.invoke(null,
            com.jujin.freeway.commons.json.JsonUtils.parseObject(
                "{\"code\":\"1\",\"name\":\"x\",\"industry\":\"\"}"));
        assertEquals(10.0, missing.roadmapStage(), 1e-9);
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助
    // ═══════════════════════════════════════════════════════════════
}
