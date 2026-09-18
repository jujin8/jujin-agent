package com.jujin.agent.data;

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
public final class WatchlistStore {

    private static final Logger LOG = LoggerFactory.getLogger(WatchlistStore.class);

    /** 文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    private final Path dir;

    public WatchlistStore(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.STORE_WATCHLIST);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 单锁串行化 load-modify-save，防并发读改写互相覆盖。 */
    private final Object ioLock = new Object();

    public Set<String> load(Market market) {
        synchronized (ioLock) { return loadLocked(market); }
    }

    /**
     * 原子读-改-写（添加/删除/watch 等一切变更的唯一入口）。
     * 旧形态是调用方各自 load+save——两步之间无序列化，并发下互相覆盖；
     * 且"文件在而列表空"与"文件损坏"都被 reseed 成演示票。
     */
    public Set<String> update(Market market, java.util.function.UnaryOperator<Set<String>> mutate) {
        synchronized (ioLock) {
            Set<String> next = mutate.apply(loadLocked(market));
            saveLocked(market, next);
            return next;
        }
    }

    private Set<String> loadLocked(Market market) {
        Path file = dir.resolve(market.name().toLowerCase() + ".json");
        if (!Files.exists(file)) {
            Set<String> defaults = defaultWatchlist(market);
            saveLocked(market, defaults); // 仅首访播种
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
                Path bak = dir.resolve(market.name().toLowerCase() + ".corrupt-"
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

    public void save(Market market, Set<String> stocks) {
        synchronized (ioLock) { saveLocked(market, stocks); }
    }

    private void saveLocked(Market market, Set<String> stocks) {
        try {
            var list = new ArrayList<>(new LinkedHashSet<>(stocks));
            var obj = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            obj.put("market", market.name());
            obj.put("stocks", list);
            AtomicFile.writeString(
                dir.resolve(market.name().toLowerCase() + ".json"),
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
