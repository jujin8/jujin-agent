package com.jujin.agent.quant.backtest;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.lang.reflect.Proxy;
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

    /**
     * D14 回归：逻辑内容相同，仅数据文件 mtime 变化（WAL checkpoint/复制/touch）
     * 不能导致缓存未命中。旧实现读 mtime，会在这里重新计算。
     */
    @Test
    void sameLogicalContentHitsAfterMtimeChanges(@TempDir Path home) throws Exception {
        Path data = StoragePaths.data();
        Files.createDirectories(data);
        Path quote = data.resolve(StoragePaths.DB_QUOTE);
        Files.writeString(quote, "same-content");

        var first = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, null, null, null).withAppDir(home);
        first.saveToDisk(DATE, List.of(score()));

        Files.setLastModifiedTime(quote, FileTime.fromMillis(
            Files.getLastModifiedTime(quote).toMillis() + 60_000L));

        var second = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, null, null, null).withAppDir(home);
        assertEquals(1, second.loadFromDisk(DATE).size(),
            "mtime 变化但逻辑数据版本未变，必须仍然命中缓存");
    }

    /** 逻辑数据版本变化时必须换 cache key，不能复用旧评分。 */
    @Test
    void logicalVersionChangeInvalidatesCache(@TempDir Path home) throws Exception {
        var first = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, versionedStore("factor-v1"), null, null)
            .withAppDir(home);
        first.saveToDisk(DATE, List.of(score()));
        assertEquals(1, first.loadFromDisk(DATE).size());

        var same = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, versionedStore("factor-v1"), null, null)
            .withAppDir(home);
        assertEquals(1, same.loadFromDisk(DATE).size(), "同逻辑版本应命中");

        var changed = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, versionedStore("factor-v2"), null, null)
            .withAppDir(home);
        assertNull(changed.loadFromDisk(DATE), "逻辑版本变化必须未命中");
    }

    /** 只需要 dataVersion；其余读方法不会被 save/load 调用。 */
    private static FactorStorePort versionedStore(String version) {
        return (FactorStorePort) Proxy.newProxyInstance(
            ScoringSignalProviderCacheTest.class.getClassLoader(),
            new Class<?>[]{FactorStorePort.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "dataVersion" -> version;
                case "getAllFactorsForDate", "getAllTechForDate", "getFactors" -> Map.of();
                case "availableDates" -> List.of();
                case "latestAvailableDate" -> java.util.Optional.empty();
                case "totalFactorCount" -> 0L;
                default -> null;
            });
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
