package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.store.NodeDetailCache;
import com.jujin.agent.assess.store.NodeDetailStore;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

/** 本地节点明细缓存：{@code accounts/<id>/diagnosis/node-cache/}。 */
public final class FileNodeDetailStore implements NodeDetailStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileNodeDetailStore.class);

    private final Path home;

    @Inject
    public FileNodeDetailStore(@Inject("homeDir") Path home) {
        this.home = home;
        migrateLegacyOnce();
    }

    @Override
    public void save(String accountId, String code, Market market, String style, String mode,
                     LocalDate date, Map<String, Detail> nodes) {
        String json = NodeDetailCache.toJson(nodes);
        if (json == null) return;
        try {
            Path file = file(accountId, market, code, date, style, mode);
            Files.createDirectories(file.getParent());
            AtomicFile.writeString(file, json);
        } catch (IOException e) {
            LOG.warn("NodeDetailCache save failed {} {}: {}", code, style, e.getMessage());
        }
    }

    @Override
    public Map<String, Detail> load(String accountId, String code, Market market, String style,
                                    String mode, LocalDate date) {
        try {
            Path file = file(accountId, market, code, date, style, mode);
            if (!Files.exists(file)) return null;
            return NodeDetailCache.fromJson(Files.readString(file));
        } catch (Exception e) {
            LOG.debug("NodeDetailCache load miss {} {} {}: {}", code, style, date, e.getMessage());
            return null;
        }
    }

    @Override
    public boolean exists(String accountId, String code, Market market, String style,
                          String mode, LocalDate date) {
        return Files.exists(file(accountId, market, code, date, style, mode));
    }

    private Path file(String accountId, Market market, String code, LocalDate date,
                      String style, String mode) {
        String m = sanitize((mode == null || mode.isBlank()) ? "full" : mode);
        String s = sanitize(style == null || style.isBlank() ? "value" : style);
        return home.resolve(accountDir(accountId))
            .resolve(market.name() + "_" + code + "_" + date + "_" + m + "_" + s + ".json");
    }

    private static String sanitize(String v) {
        return NodeDetailCache.sanitize(v);
    }

    private static String accountDir(String accountId) {
        return StoragePaths.accountDiagnosisNodeCache(accountId);
    }

    /**
     * 旧版本把节点明细写在全局 {@code store/diagnosis/node-cache}，没有账户维度。
     * 迁移时归入 {@code local}（与自选/组合/诊断记忆同一口径），目标已存在则跳过。
     */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_NODE_CACHE);
        if (!Files.isDirectory(legacy)) return;
        Path target = home.resolve(accountDir(DiagnosisMemories.LEGACY_ACCOUNT));
        try {
            Files.createDirectories(target);
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    if (!f.getFileName().toString().endsWith(".json")) continue;
                    Path dest = target.resolve(f.getFileName());
                    if (Files.exists(dest)) continue;
                    Files.move(f, dest);
                }
            }
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("[node-cache] 旧节点缓存迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }
}
