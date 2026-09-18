package com.jujin.agent.data.db;

import com.jujin.agent.data.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复权因子单一实例一致性（P0 回归锚）：KlineStore 与写侧共享同一实例时，
 * save 之后读必须立即反映；撕裂半行只丢该行、不毁整文件。
 */
class AdjFactorStoreTest {

    @Test
    void saveIsVisibleThroughSharedInstanceImmediately(@TempDir Path dir) {
        var shared = new AdjFactorStore(dir);
        var d = LocalDate.of(2026, 9, 1);
        // 先读空（旧实现在此把空结果永久缓存 → 之后 save 也看不见）
        assertEquals(1.0, shared.factorAt("600519", d));
        shared.save("600519", Market.CN, List.of(new AdjFactorStore.FactorPoint(d, 2.0)));
        assertEquals(2.0, shared.factorAt("600519", d),
            "同一实例：save 后读必须立刻反映");
    }

    @Test
    void tornLineOnlyDropsItself(@TempDir Path dir) throws Exception {
        var f = dir.resolve("market/kline/adj/600000.jsonl");
        java.nio.file.Files.createDirectories(f.getParent());
        java.nio.file.Files.writeString(f, """
            {"date":"2026-01-01","factor":1.0}
            {"date":"2026-06-01","fact torn-half-line
            {"date":"2026-08-01","factor":1.5}
            """);
        var store = new AdjFactorStore(dir);
        assertEquals(1.5, store.factorAt("600000", LocalDate.of(2026, 9, 1)),
            "撕裂行只丢该行，其余变化点必须存活");
    }
}
