package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.NodeDetailCache;
import com.jujin.agent.assess.store.NodeDetailStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 节点明细缓存必须账户隔离；旧全局缓存迁入 local。 */
class NodeDetailStoreTest {

    private static final LocalDate D = LocalDate.of(2026, 1, 5);

    @Test
    void cacheIsAccountScoped(@TempDir Path home) {
        var store = new FileNodeDetailStore(home);
        var nodes = Map.of("pm", new NodeDetailStore.Detail("最终结论", 100, "bullish", "HOLD"));
        store.save("alice", "600519", Market.CN, "value", "full", D, nodes);

        assertTrue(store.exists("alice", "600519", Market.CN, "value", "full", D));
        assertEquals("HOLD", store.load("alice", "600519", Market.CN, "value", "full", D)
            .get("pm").summary());
        assertFalse(store.exists("bob", "600519", Market.CN, "value", "full", D));
        assertNull(store.load("bob", "600519", Market.CN, "value", "full", D));
    }

    @Test
    void legacyGlobalCacheIsNotMigratedAtRuntime(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_NODE_CACHE);
        Files.createDirectories(legacy);
        var obj = JsonUtils.object();
        StoreFormat.putVersion(obj, NodeDetailCache.FORMAT_VERSION);
        var nd = JsonUtils.object();
        nd.put("label", "最终结论");
        nd.put("progress", 100);
        nd.put("sentiment", "bullish");
        nd.put("summary", "旧缓存");
        obj.put("pm", nd);
        Files.writeString(legacy.resolve("CN_600519_2026-01-05_full_value.json"),
            JsonUtils.toJson(obj));

        var store = new FileNodeDetailStore(home);

        assertNull(store.load("local", "600519", Market.CN, "value", "full", D),
            "旧全局缓存不再自动归入 local 账户");
        assertTrue(Files.exists(legacy.resolve("CN_600519_2026-01-05_full_value.json")),
            "旧文件保留原处，等离线迁移");
    }
}
