package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.FactorPoint;

/**
 * 复权因子单一实例一致性（P0 回归锚）：KlineStore 与写侧共享同一实例时，
 * save 之后读必须立即反映。
 *
 * <p>（"撕裂半行只丢该行"一条随文件模式一起删除 —— 现在只有 {@code quote.db.adj_factor}
 * 一个后端，不存在半行。）
 */
class AdjFactorStoreTest {

    @Test
    void saveIsVisibleThroughSharedInstanceImmediately(@TempDir Path dir) {
        var shared = new AdjFactorStore(dir);
        var d = LocalDate.of(2026, 9, 1);
        // 先读空（旧实现在此把空结果永久缓存 → 之后 save 也看不见）
        assertEquals(1.0, shared.factorAt("600519", d));
        shared.save("600519", Market.CN, List.of(new FactorPoint(d, 2.0)));
        assertEquals(2.0, shared.factorAt("600519", d),
            "同一实例：save 后读必须立刻反映");
    }

}
