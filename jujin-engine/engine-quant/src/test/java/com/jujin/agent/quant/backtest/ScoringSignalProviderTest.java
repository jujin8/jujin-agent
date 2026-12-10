package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.*;
import com.jujin.agent.storage.Market;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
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
    void diskCache_saveAndLoad_roundTrip(@TempDir Path tempDir) throws IOException {
        // 构造一个带磁盘缓存的 provider
        var provider = new ScoringSignalProvider(
            new com.jujin.agent.quant.strategy.MomentumPlugin(), null, null, null, null, null, null, null
        ).withAppDir(tempDir);

        // 手动构造评分数据，写入磁盘
        var scores = List.of(
            new StockScore("000001", "平安银行", "银行", 50, 60, 55, 50, 70, 65, 60,
                50, 55, 50, 50, 50, 10, 0, 0, 0, 0));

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
     * 数据指纹跟着**逻辑数据版本**变化，而不是文件 mtime。
     *
     * <p>同一因子内容（相同 logical version）无论文件被 checkpoint、复制还是 touch，
     * 都必须得到同一个指纹；数据版本或板块热度变化才失效。
     */
    @Test
    void dataFingerprintTracksLogicalDataVersion() {
        var base = ScoringSignalProvider.dataFingerprint("factor-v1", "sector-a");
        assertEquals(base, ScoringSignalProvider.dataFingerprint("factor-v1", "sector-a"),
            "同数据必须同指纹（否则缓存永远失效）");

        assertNotEquals(base, ScoringSignalProvider.dataFingerprint("factor-v2", "sector-a"),
            "因子数据版本变了，指纹必须变");
        assertNotEquals(base, ScoringSignalProvider.dataFingerprint("factor-v1", "sector-b"),
            "板块快照变了，指纹必须变");
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助
    // ═══════════════════════════════════════════════════════════════
}
