package com.jujin.agent.local.storage.account;

import com.jujin.agent.storage.Market;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.storage.AccountContext;

import com.jujin.agent.local.storage.account.WatchlistStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 自选列表的行为基线 —— 账户下沉（多账户）之前必须先钉住现有语义。
 *
 * <p>当前维度只有 {@link Market}（{@code store/watchlist/{market}.json}），
 * 没有账户维度。下沉后路径会变成 {@code store/accounts/<id>/watchlist/{market}.json}，
 * <b>以下每一条语义都必须原样保留</b>，只是文件换位置。
 *
 * <p>本类同时锁住两条已修过的降级护栏（避免回退）：
 * <ul>
 *   <li>空列表是合法用户状态（清空自选），不能被 reseed 成演示票；</li>
 *   <li>文件损坏要<b>备份</b>后回落默认，且在下一次 save 前不覆盖原件。</li>
 * </ul>
 */
class WatchlistStoreTest {

    /** 账户分区后自选落盘位置：{@code store/accounts/<local>/watchlist}。 */
    private static Path watchlistDir(Path homeDir) {
        return homeDir.resolve(StoragePaths.accountPath(AccountContext.LOCAL_ID, "watchlist"));
    }

    // ── 播种与隔离 ─────────────────────────────────────────

    @Test
    void firstAccess_seedsPerMarketDefaults(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);

        var cn = store.load(AccountContext.LOCAL_ID, Market.CN);
        var us = store.load(AccountContext.LOCAL_ID, Market.US);
        var hk = store.load(AccountContext.LOCAL_ID, Market.HK);

        assertFalse(cn.isEmpty(), "CN 首访要播种默认自选");
        assertFalse(us.isEmpty());
        assertFalse(hk.isEmpty());
        assertTrue(cn.contains("600519"), "CN 默认含 600519");
        assertTrue(us.contains("AAPL"), "US 默认含 AAPL");
        assertTrue(hk.contains("00700"), "HK 默认含 00700");
        // 三市场互不污染
        assertFalse(cn.contains("AAPL"));
        assertFalse(us.contains("600519"));
    }

    @Test
    void marketsArePersistedToSeparateFiles(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        store.load(AccountContext.LOCAL_ID, Market.CN);
        store.load(AccountContext.LOCAL_ID, Market.US);

        Path dir = watchlistDir(homeDir);
        assertTrue(Files.exists(dir.resolve("cn.json")));
        assertTrue(Files.exists(dir.resolve("us.json")));
        assertFalse(Files.exists(dir.resolve("hk.json")), "未访问的市场不落盘");
    }

    /** 两个账户同名市场、同名股票都不能互相看见 —— 账户是显式参数，不靠全局切换。 */
    @Test
    void accountsAreIsolatedByExplicitId(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        store.update("local", Market.CN, s -> { s.clear(); s.add("999999"); return s; });

        var family = store.load("family", Market.CN);
        assertFalse(family.contains("999999"), "family 不得看到 local 的自选");
        assertTrue(family.contains("600519"), "新账户首访播种默认自选");

        store.update("family", Market.CN, s -> { s.clear(); s.add("000001"); return s; });
        assertEquals(Set.of("999999"), store.load("local", Market.CN), "local 数据不受 family 修改影响");
        assertEquals(Set.of("000001"), store.load("family", Market.CN));
    }

    @Test
    void invalidAccountIdIsRejected(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        assertThrows(IllegalArgumentException.class, () -> store.load("../escape", Market.CN));
    }

    // ── update 是唯一变更入口，且原子 ───────────────────────

    @Test
    void update_addAndRemoveRoundTrips(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        store.load(AccountContext.LOCAL_ID, Market.CN);

        store.update(AccountContext.LOCAL_ID, Market.CN, s -> { s.add("999999"); return s; });
        assertTrue(store.load(AccountContext.LOCAL_ID, Market.CN).contains("999999"));

        store.update(AccountContext.LOCAL_ID, Market.CN, s -> { s.remove("999999"); return s; });
        assertFalse(store.load(AccountContext.LOCAL_ID, Market.CN).contains("999999"));
    }

    @Test
    void update_deduplicates(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        var next = store.update(AccountContext.LOCAL_ID, Market.CN, s -> {
            var copy = new LinkedHashSet<>(s);
            copy.add("600519"); // 已存在
            copy.add("600519");
            return copy;
        });
        assertEquals(1, next.stream().filter("600519"::equals).count());
    }

    /** 空列表是合法状态：清空自选后必须保持为空，不能被 reseed。 */
    @Test
    void emptyList_isLegalState_notReseeded(@TempDir Path homeDir) {
        var store = new WatchlistStore(homeDir);
        store.load(AccountContext.LOCAL_ID, Market.CN);

        store.update(AccountContext.LOCAL_ID, Market.CN, s -> { s.clear(); return s; });

        assertTrue(store.load(AccountContext.LOCAL_ID, Market.CN).isEmpty(), "清空后必须保持为空");
        assertTrue(new WatchlistStore(homeDir).load(AccountContext.LOCAL_ID, Market.CN).isEmpty(), "重启后仍为空");
    }

    // ── 降级护栏 ───────────────────────────────────────────

    @Test
    void corruptFile_isBackedUpAndOriginalsNotOverwritten(@TempDir Path homeDir) throws Exception {
        Path dir = watchlistDir(homeDir);
        Files.createDirectories(dir);
        Path file = dir.resolve("cn.json");
        Files.writeString(file, "{ 这不是合法 JSON");
        String original = Files.readString(file);

        var store = new WatchlistStore(homeDir);
        var loaded = store.load(AccountContext.LOCAL_ID, Market.CN);
        assertFalse(loaded.isEmpty(), "损坏时回落默认自选");

        try (var s = Files.list(dir)) {
            var backups = s.filter(p -> p.getFileName().toString().contains("corrupt")).toList();
            assertEquals(1, backups.size(), "损坏文件必须备份一份");
            assertEquals(original, Files.readString(backups.get(0)), "备份必须是原始内容");
        }
        assertEquals(original, Files.readString(file), "下一次 save 之前不得覆盖原件");
    }

    /** 损坏文件回落的默认自选必须是可变副本：随后 update 加自选不能抛 UnsupportedOperationException。 */
    @Test
    void corruptFileFallbackAllowsSubsequentUpdate(@TempDir Path homeDir) throws Exception {
        Path dir = watchlistDir(homeDir);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("cn.json"), "{ 这不是合法 JSON");

        var store = new WatchlistStore(homeDir);
        assertFalse(store.load(AccountContext.LOCAL_ID, Market.CN).isEmpty());
        var updated = assertDoesNotThrow(() -> store.update(AccountContext.LOCAL_ID, Market.CN,
            s -> { s.add("000001"); return s; }));
        assertTrue(updated.contains("000001"));

        var reloaded = new WatchlistStore(homeDir).load(AccountContext.LOCAL_ID, Market.CN);
        assertTrue(reloaded.contains("000001"));
    }

    @Test
    void missingVersionField_isTreatedAsV1(@TempDir Path homeDir) throws Exception {
        Path dir = watchlistDir(homeDir);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("cn.json"), "{\"stocks\":[\"000001\"]}");

        assertEquals(Set.of("000001"), new WatchlistStore(homeDir).load(AccountContext.LOCAL_ID, Market.CN),
            "旧文件无 v 字段视为 v1，结构兼容");
    }

    @Test
    void persistedFile_hasVersionAndMarket(@TempDir Path homeDir) throws Exception {
        var store = new WatchlistStore(homeDir);
        store.load(AccountContext.LOCAL_ID, Market.CN);

        String json = Files.readString(watchlistDir(homeDir).resolve("cn.json"));
        assertTrue(json.contains("\"v\""), "必须写入格式版本");
        assertTrue(json.contains("\"market\""), "必须写入市场标记");
    }
}
