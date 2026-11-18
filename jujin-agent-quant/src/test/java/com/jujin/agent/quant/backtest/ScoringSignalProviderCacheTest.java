package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** D14：生产工厂启用磁盘缓存，历史回测缓存按写入时间保留且原子落盘。 */
class ScoringSignalProviderCacheTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    private static StockScore score() {
        return new StockScore("000001", "平安银行", "银行", 50, 60, 55, 50, 70, 65, 60,
            50, 55, 50, 50, 50, 10, 0, 0, 0, 0);
    }

    @Test
    void productionFactoryEnablesDiskCache() {
        var factory = new ScoringSignalProviderFactory(null, null, null, null, null, null, null, 7);
        var provider = factory.create(new MomentumPlugin(), Map.of(), null);
        assertTrue(provider.diskCacheEnabled(), "生产工厂必须调用 withAppDir");
    }

    @Test
    void historicalBacktestCacheSurvivesCleanup(@TempDir Path home) throws Exception {
        var provider = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, null, null, null).withAppDir(home);
        provider.saveToDisk(DATE, List.of(score()));

        Path dir = home.resolve("outputs/batch/cache");
        Path file;
        try (var files = Files.list(dir)) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        // 回测日期在一年前，但缓存刚写入 —— 不能被“文件名日期”误删。
        provider.cleanStaleCache(dir, DATE);
        assertTrue(Files.exists(file), "刚写入的历史回测缓存必须保留");
        assertEquals(1, provider.loadFromDisk(DATE).size());
    }
}
