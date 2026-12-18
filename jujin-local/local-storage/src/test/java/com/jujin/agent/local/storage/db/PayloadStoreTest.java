package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `(code, as_of, payload)` 存储 —— 六个 JSONL 缓存的落点。
 *
 * <p>验收三条（对应旧 JSONL 的三个真实毛病）：
 * <ol>
 *   <li>**幂等**：同一天重采不会堆重复行（旧 append 会）</li>
 *   <li>**as-of 语义**：只返回该日及之前，且升序（与旧逐行过滤一致）</li>
 *   <li>**保留期**：一条 DELETE 清掉过期行，不再靠滚动归档文件</li>
 * </ol>
 */
class PayloadStoreTest {

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public <T> T resolve(SymbolSpec<T> spec) { return spec.defaultValue(); }
            @Override public String expand(String input) { return input; }
        };
    }

    private PayloadStore store(Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        return new PayloadStore(dbs);
    }

    /** 同一天写两次 → 只留一行（旧 JSONL 会写两行，读出来重复）。 */
    @Test
    void sameDayWriteIsIdempotent(@TempDir Path dir) {
        var store = store(dir);
        LocalDate d = LocalDate.of(2026, 11, 6);
        store.upsert("news", "600519", d, "{\"date\":\"2026-11-06\",\"title\":\"A\",\"text\":\"x\"}");
        store.upsert("news", "600519", d, "{\"date\":\"2026-11-06\",\"title\":\"A\",\"text\":\"x\"}");

        assertEquals(1, store.all("news", "600519").size(), "重复写必须覆盖而不是追加");
    }

    /** as-of 查询：只要该日及之前，升序返回。 */
    @Test
    void queryAsOfFiltersAndSorts(@TempDir Path dir) {
        var store = store(dir);
        store.upsert("valuation", "600519", LocalDate.of(2026, 11, 4), "{\"date\":\"2026-11-04\"}");
        store.upsert("valuation", "600519", LocalDate.of(2026, 11, 6), "{\"date\":\"2026-11-06\"}");
        store.upsert("valuation", "600519", LocalDate.of(2026, 11, 5), "{\"date\":\"2026-11-05\"}");

        var rows = store.queryAsOf("valuation", "600519", LocalDate.of(2026, 11, 5));
        assertEquals(2, rows.size(), "11-06 的行不该出现");
        assertEquals(LocalDate.of(2026, 11, 4), rows.get(0).asOf(), "必须升序");
        assertEquals(LocalDate.of(2026, 11, 5), rows.get(1).asOf());
    }

    /** 保留期：早于 cutoff 的行被删，边界（等于 cutoff）保留。 */
    @Test
    void purgeBeforeKeepsBoundary(@TempDir Path dir) {
        var store = store(dir);
        store.upsert("news", "600519", LocalDate.of(2026, 1, 1), "{\"date\":\"2026-01-01\"}");
        store.upsert("news", "600519", LocalDate.of(2026, 6, 1), "{\"date\":\"2026-06-01\"}");

        int removed = store.purgeBefore("news", LocalDate.of(2026, 6, 1));
        assertEquals(1, removed);
        assertEquals(List.of(LocalDate.of(2026, 6, 1)),
            store.all("news", "600519").stream().map(PayloadStore.Row::asOf).toList(),
            "边界日必须保留（cutoff 是「早于」而不是「不晚于」）");
    }

    /** 表名白名单：没登记的表不能拼进 SQL。 */
    @Test
    void unknownTableRejected(@TempDir Path dir) {
        var store = store(dir);
        assertThrows(IllegalArgumentException.class,
            () -> store.upsert("news; DROP TABLE bars", "600519", MarketTime.today(), "{}"));
    }

    /** latest/earliest 走聚合，不做全量读。 */
    @Test
    void latestAndEarliest(@TempDir Path dir) {
        var store = store(dir);
        assertTrue(store.latest("margin", "600519").isEmpty(), "没有数据时不许给假日期");
        store.upsert("margin", "600519", LocalDate.of(2026, 3, 1), "{\"date\":\"2026-03-01\"}");
        store.upsert("margin", "600519", LocalDate.of(2026, 9, 1), "{\"date\":\"2026-09-01\"}");
        assertEquals(LocalDate.of(2026, 9, 1), store.latest("margin", "600519").orElseThrow());
        assertEquals(LocalDate.of(2026, 3, 1), store.earliest("margin", "600519").orElseThrow());
    }

    /** 一行 JSON 里的日期能被正确取出（写入侧不用再传一遍日期）。 */
    @Test
    void dateOfParsesJsonLine() {
        assertEquals(LocalDate.of(2026, 11, 6),
            PayloadStore.dateOf("{\"date\":\"2026-11-06\",\"title\":\"x\"}"));
    }
}
