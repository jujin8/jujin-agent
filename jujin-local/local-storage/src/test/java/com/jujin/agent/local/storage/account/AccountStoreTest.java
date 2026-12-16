package com.jujin.agent.local.storage.account;

import com.jujin.agent.storage.Market;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.storage.AccountContext;

import com.jujin.agent.local.storage.account.WatchlistStore;

import com.jujin.agent.local.storage.account.AccountStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户分区：账户是**数据分区**，不是身份。
 *
 * <p>本类锁住三件事：
 * <ol>
 *   <li>首装即用 —— 无登录也有 {@code local} 账户，且它被持久化为当前账户；</li>
 *   <li>切账户即换数据域 —— 两个账户的自选/持仓物理隔离，互不可见；</li>
 *   <li>accountId 是路径片段 —— 非法 id（{@code ../}、斜杠等）必须在写入前被拒，
 *       否则等于开放任意路径读写。</li>
 * </ol>
 */
class AccountStoreTest {

    // ── 首装与持久化 ───────────────────────────────────────

    @Test
    void firstRun_seedsLocalAccountAsCurrent(@TempDir Path homeDir) {
        var store = new AccountStore(homeDir);

        assertEquals(AccountContext.LOCAL_ID, store.current().accountId());
        assertEquals("本地账户", store.current().accountName());
        assertNull(store.current().operatorId(), "本地场景不伪造 operator 身份");
        assertTrue(store.current().isLocal());
        assertTrue(Files.exists(homeDir.resolve(StoragePaths.ACCOUNTS_FILE)), "首装必须落盘");
    }

    @Test
    void currentAccountSurvivesRestart(@TempDir Path homeDir) {
        var s1 = new AccountStore(homeDir);
        s1.create("family", "家人账户", Market.CN);
        s1.switchTo("family");

        var s2 = new AccountStore(homeDir);   // 模拟重启
        assertEquals("family", s2.current().accountId(), "当前账户必须持久化");
        assertEquals(2, s2.list().size());
    }

    @Test
    void createIsIdempotent(@TempDir Path homeDir) {
        var store = new AccountStore(homeDir);
        var a = store.create("sim", "模拟盘", Market.CN);
        var b = store.create("sim", "另一个名字", Market.US);

        assertEquals(a.accountId(), b.accountId());
        assertEquals("模拟盘", b.accountName(), "重复创建不得改名（幂等）");
        assertEquals(2, store.list().size());
    }

    @Test
    void switchToUnknownAccount_throws(@TempDir Path homeDir) {
        var store = new AccountStore(homeDir);
        assertThrows(IllegalArgumentException.class, () -> store.switchTo("nope"));
        assertEquals(AccountContext.LOCAL_ID, store.current().accountId(), "失败不得改变当前账户");
    }

    // ── 安全闸：accountId 是路径片段 ─────────────────────────

    @Test
    void illegalAccountId_isRejected(@TempDir Path homeDir) {
        var store = new AccountStore(homeDir);
        for (String bad : List.of("../escape", "a/b", "", "x".repeat(65), "账户", "a b")) {
            assertFalse(StoragePaths.isValidAccountId(bad), "应判非法: " + bad);
            assertThrows(RuntimeException.class, () -> store.create(bad, "x", Market.CN),
                "create 必须拒绝非法 id: " + bad);
            assertThrows(RuntimeException.class, () -> store.switchTo(bad),
                "switchTo 必须拒绝非法 id: " + bad);
        }
        assertTrue(StoragePaths.isValidAccountId("local"));
        assertTrue(StoragePaths.isValidAccountId("family_2-A"));
    }

    @Test
    void corruptAccountsFile_fallsBackToLocalWithoutCrashing(@TempDir Path homeDir) throws Exception {
        Files.createDirectories(homeDir);
        java.nio.file.Path accountsFile = homeDir.resolve(StoragePaths.ACCOUNTS_FILE);
        Files.createDirectories(accountsFile.getParent());
        Files.writeString(accountsFile, "{ 不是 json");

        var store = new AccountStore(homeDir);

        assertEquals(AccountContext.LOCAL_ID, store.current().accountId(), "损坏时回落 local 自愈");
        assertEquals(1, store.list().size());
        try (var files = Files.list(accountsFile.getParent())) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith("accounts.json.corrupt-")),
                "损坏原文件必须先备份，不能被 seed 覆盖丢失");
        }
    }

    // ── 隔离：切账户即换数据域 ───────────────────────────────

    @Test
    void watchlistsAreIsolatedPerAccount(@TempDir Path homeDir) {
        var accounts = new AccountStore(homeDir);
        accounts.create("family", "家人账户", Market.CN);
        var wl = new WatchlistStore(homeDir);

        // 账户由调用方显式传入；这里不再靠 switchTo 改全局当前账户。
        wl.update(AccountContext.LOCAL_ID, Market.CN,
            s -> { s.clear(); s.add("999999"); return s; });
        assertEquals(Set.of("999999"), wl.load(AccountContext.LOCAL_ID, Market.CN));

        var family = wl.load("family", Market.CN);
        assertFalse(family.contains("999999"), "family 不得看到 local 的自选");
        assertTrue(family.contains("600519"), "新账户首访播种默认自选（既有行为）");

        wl.update("family", Market.CN, s -> { s.clear(); s.add("000001"); return s; });
        assertEquals(Set.of("999999"), wl.load(AccountContext.LOCAL_ID, Market.CN),
            "family 修改不影响 local");
        assertEquals(Set.of("000001"), wl.load("family", Market.CN));
    }

    @Test
    void legacyWatchlistLayout_isNotMigratedAtRuntime(@TempDir Path homeDir) throws Exception {
        // 迁移窗口已关闭：旧布局 store/watchlist/cn.json 不会被启动时自动搬走。
        Path legacy = homeDir.resolve(StoragePaths.STORE_WATCHLIST);
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("cn.json"),
            "{\"v\":1,\"market\":\"CN\",\"stocks\":[\"600519\",\"000858\"]}");

        new WatchlistStore(homeDir);

        assertTrue(Files.exists(legacy.resolve("cn.json")), "旧文件应保留原处，等离线迁移");
        assertFalse(Files.exists(homeDir.resolve(
                StoragePaths.accountPath(AccountContext.LOCAL_ID, "watchlist"))
            .resolve("cn.json")), "运行时不得自动搬到 local 账户分区");
    }

    @Test
    void accountDirsAreDistinctPaths(@TempDir Path homeDir) {
        assertEquals("accounts/local",
            StoragePaths.accountDir(AccountContext.LOCAL_ID));
        assertEquals("accounts/family/watchlist",
            StoragePaths.accountPath("family", "watchlist"));
        assertNotEquals(StoragePaths.accountDir("a"), StoragePaths.accountDir("b"));
    }
}
