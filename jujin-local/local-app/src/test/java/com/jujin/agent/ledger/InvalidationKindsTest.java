package com.jujin.agent.ledger;

import com.jujin.agent.ledger.model.LedgerModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.local.storage.db.AccountDatabases;

/**
 * 失效条件种类计数 —— 这个指标要用来**做决策**（建静态预警 vs 让 agent 复查），
 * 所以"算错"比"算少"更糟。
 */
class InvalidationKindsTest {

    private static final String ACC = "local";

    /** 解析：d 抽取 kind 并去重/小写；容忍多余字段。 */
    @Test
    void parsesKindsDeduplicated() {
        var json = "[{\"kind\":\"price_below\",\"value\":\"21\"},"
            + "{\"kind\":\"Price_Below\",\"value\":\"22\"},"
            + "{\"kind\":\"event\",\"value\":\"批价跌破1500\"}]";
        assertEquals(List.of("price_below", "event"),
            AttributionStore.parseInvalidationKinds(json), "同种类只算一次，大小写归一");
    }

    /** 坏 JSON → **返回空**，不猜默认值：猜出来的数据会污染那个决策依据。 */
    @Test
    void malformedIsEmptyNotGuessed() {
        assertEquals(List.of(), AttributionStore.parseInvalidationKinds("not json"));
        assertEquals(List.of(), AttributionStore.parseInvalidationKinds("[]"));
        assertEquals(List.of(), AttributionStore.parseInvalidationKinds(null));
        assertEquals(List.of(), AttributionStore.parseInvalidationKinds("[{\"oops\":1}]"));
    }

    /** 同一份结果重跑不重复计数（与账本同一幂等闸）。 */
    @Test
    void countsAccumulateOncePerRecord(@TempDir Path homeDir) throws Exception {
        var store = new AttributionStore(new AccountDatabases(homeDir));
        String json = "[{\"kind\":\"price_above\"},{\"kind\":\"event\"}]";

        store.recordInvalidationKinds(ACC, json);
        store.recordInvalidationKinds(ACC, json);   // 再来一次 = 再来一条诊断

        var kinds = store.invalidationKinds(ACC);
        assertEquals(2, kinds.size(), "两种 kind");
        // 每次记录内部按 kind 去重 → 一条诊断里同 kind 只 +1；两次记录 → 每 kind n=2
        assertEquals(4, kinds.stream().mapToLong(LedgerModels.KindCount::n).sum(),
            "两次诊断 × 每诊断 2 种 = 4");
    }
}
