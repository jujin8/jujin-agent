package com.jujin.agent.local.market.adapter;

import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.LimitUpCache;
import com.jujin.agent.storage.model.DataTopic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** asOf 回放不能污染 LimitUpCache —— 上游失败时会落一份 ztCount=0 且日后不补正的假快照。 */
class DabanAdapterTest {

    @Test
    void asOfFetchDoesNotWriteLimitUpCache(@TempDir Path dir) throws Exception {
        var cache = new LimitUpCache(dir);
        var adapter = new DabanAdapter(null, null, cache);
        var date = LocalDate.of(2024, 1, 2);

        // DabanClient 为 null 时各数据源调用抛异常并被适配器吞掉，返回空；
        // 关键断言：asOf 路径不写缓存。
        var items = adapter.fetch(DataTopic.LIMIT_UP, "", Market.CN, date);

        assertTrue(items.isEmpty());
        assertTrue(cache.query(date).isEmpty(), "asOf 回放不应写入 LimitUpCache 快照");
    }
}
