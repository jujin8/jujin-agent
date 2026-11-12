package com.jujin.agent.account;

import com.jujin.agent.storage.AtomicFile;

import com.jujin.agent.storage.StoreFormat;

import com.jujin.agent.storage.AccountContext;

import com.jujin.agent.storage.StoragePaths;

import com.jujin.agent.storage.Market;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/** Persistent watchlist store — reads/writes JSON files per market. */
public final class WatchlistStore implements WatchlistPort {

    private static final Logger LOG = LoggerFactory.getLogger(WatchlistStore.class);

    /** 文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    private final Path baseDir;

    /** 账户由调用方显式传入；本类不再持有 AccountStore，也没有“当前账户”概念。 */
    @Inject
    public WatchlistStore(@Inject("homeDir") Path baseDir) {
        this.baseDir = baseDir;
        migrateLegacyLayout();
    }

    /** 指定账户的自选目录：{@code accounts/<id>/watchlist}（id 由 StoragePaths 校验）。 */
    private Path dir(String accountId) {
        return accountsDir(accountId);
    }

    private Path accountsDir(String accountId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "watchlist"));
    }

    /**
     * 旧布局一次性迁移：{@code store/watchlist/<market>.json} → {@code store/accounts/local/watchlist/}。
     *
     * <p>只在 {@code local} 账户目录尚不存在时执行（幂等、不覆盖），
     * 目标是让老用户升级后"自选还在"，而不是看到一个空列表。
     */
    private void migrateLegacyLayout() {
        Path legacy = baseDir.resolve(StoragePaths.STORE_WATCHLIST);
        if (!Files.isDirectory(legacy)) return;
        Path target = accountsDir(AccountContext.LOCAL_ID);
        if (Files.isDirectory(target)) return;   // 已迁过
        try {
            Files.createDirectories(target);
            try (var files = Files.list(legacy)) {
                for (Path f : files.toList()) {
                    if (!f.getFileName().toString().endsWith(".json")) continue;
                    Files.move(f, target.resolve(f.getFileName()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            LOG.info("自选列表旧布局已迁入 local 账户: {} → {}", legacy, target);
        } catch (IOException e) {
            LOG.error("自选列表旧布局迁移失败（旧文件保留）: {}", e.getMessage(), e);
        }
    }

    /** 单锁串行化 load-modify-save，防并发读改写互相覆盖。 */
    private final Object ioLock = new Object();

    @Override
    public Set<String> load(String accountId, Market market) {
        synchronized (ioLock) { return loadLocked(accountId, market); }
    }

    /**
     * 原子读-改-写（添加/删除/watch 等一切变更的唯一入口）。
     * 旧形态是调用方各自 load+save——两步之间无序列化，并发下互相覆盖；
     * 且"文件在而列表空"与"文件损坏"都被 reseed 成演示票。
     */
    @Override
    public Set<String> update(String accountId, Market market,
                              java.util.function.UnaryOperator<Set<String>> mutate) {
        synchronized (ioLock) {
            Set<String> next = mutate.apply(loadLocked(accountId, market));
            saveLocked(accountId, market, next);
            return next;
        }
    }

    private Set<String> loadLocked(String accountId, Market market) {
        Path dir = dir(accountId);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
        Path file = dir.resolve(market.name().toLowerCase() + ".json");
        if (!Files.exists(file)) {
            // 返回**可变**副本：播种默认值原是 Set.of（不可变），而 update() 的回调
            // 会直接在传入集合上 add/clear —— 首访即 update 会抛 UnsupportedOperationException。
            Set<String> defaults = new LinkedHashSet<>(defaultWatchlist(market));
            saveLocked(accountId, market, defaults); // 仅首访播种
            return defaults;
        }
        try {
            String json = Files.readString(file);
            JsonObject obj = JsonUtils.parseObject(json);
            StoreFormat.readVersion(obj); // 版本记录（旧文件无 v 视为 v1），结构兼容
            JsonArray arr = obj.getArray("stocks");
            Set<String> result = new LinkedHashSet<>();
            for (int i = 0; i < arr.size(); i++) result.add(arr.getString(i));
            return result; // 空列表是用户的合法状态（清空自选），不 reseed
        } catch (Exception e) {
            // 损坏文件先备份再回落默认 — 静默 reseed 会让下一次 save 抹掉原票
            try {
                Path bak = file.resolveSibling(file.getFileName() + ".corrupt-"
                    + System.currentTimeMillis() + ".json");
                Files.copy(file, bak);
                LOG.warn("Watchlist for {} unparseable ({}) — saved to {}; defaults "
                    + "returned, originals NOT overwritten until next save",
                    market, e.getMessage(), bak);
            } catch (IOException copyFail) {
                LOG.warn("Watchlist for {} unparseable and backup failed: {}",
                    market, e.getMessage());
            }
            return defaultWatchlist(market);
        }
    }

    @Override
    public void save(String accountId, Market market, Set<String> stocks) {
        synchronized (ioLock) { saveLocked(accountId, market, stocks); }
    }

    private void saveLocked(String accountId, Market market, Set<String> stocks) {
        try {
            var list = new ArrayList<>(new LinkedHashSet<>(stocks));
            var obj = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            obj.put("market", market.name());
            obj.put("stocks", list);
            AtomicFile.writeString(
                dir(accountId).resolve(market.name().toLowerCase() + ".json"),
                JsonUtils.stringify(obj));
        } catch (IOException e) {
            LOG.warn("Failed to save watchlist for {}", market, e);
        }
    }

    private static Set<String> defaultWatchlist(Market market) {
        return switch (market) {
            case US -> Set.of("AAPL","TSLA","MSFT","GOOGL","NVDA","META","AMZN","BABA","NIO","JD");
            case HK -> Set.of("00700","09988","00388","00941","01810","02318","09618","02015","09888","09626");
            default -> Set.of("600519","000858","688017","601318","600036","000333","002475","300750","603259","600809");
        };
    }
}
