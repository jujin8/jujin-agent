package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.store.DiagnosisMemoryStore;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地诊断记忆：{@code accounts/<id>/diagnosis/memory/}。
 *
 * <p>负责旧位置迁移（全局 memory、{@code market/memory}、旧文件名），
 * 记忆的 TTL/轮转/反思仍由 {@link DiagnosisMemory} 处理。
 */
public final class FileDiagnosisMemoryStore implements DiagnosisMemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileDiagnosisMemoryStore.class);

    private final Path home;
    private final Clock clock;

    @Inject
    public FileDiagnosisMemoryStore(@Inject("homeDir") Path home, Clock clock) {
        this.home = home;
        this.clock = clock;
        migrateLegacyOnce();
    }

    @Override
    public MemoryIO forAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException(
                "诊断记忆必须指定账户（没有 accountId 就无法回答这条经验属于谁）");
        }
        Path dir = home.resolve(StoragePaths.accountDiagnosisMemory(accountId));
        try {
            Files.createDirectories(dir);
        } catch (IOException ignored) {}
        var io = new MemoryFileIO(dir, clock);
        io.migrateFromOldLocation(home);   // 更老的位置：market/memory
        return io;
    }

    @Override
    public List<String> accounts() {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (var s = Files.list(root)) {
            s.filter(Files::isDirectory)
                .filter(p -> StoragePaths.isValidAccountId(p.getFileName().toString()))
                .forEach(p -> out.add(p.getFileName().toString()));
        } catch (IOException e) {
            LOG.warn("[memory] 列账户目录失败 {}：{}", root, e.getMessage());
        }
        out.sort(String::compareTo);
        return out;
    }

    /**
     * 把全局的 {@code store/diagnosis/memory} 搬进 {@code local} 账户，**只做一次**。
     *
     * <p>条件与 {@code WatchlistStore} 一致：目标已有数据就不动（宁可不迁，也不要覆盖）；
     * 搬完删掉旧目录，避免下次启动重复判断。
     */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        if (!Files.isDirectory(legacy)) return;
        Path target = home.resolve(StoragePaths.accountDiagnosisMemory(DiagnosisMemories.LEGACY_ACCOUNT));
        try {
            boolean hasData = false;
            if (Files.isDirectory(target)) {
                try (var existing = Files.list(target)) {
                    hasData = existing.findAny().isPresent();
                }
            }
            if (hasData) {
                LOG.info("[memory] {} 已有账户数据，跳过旧记忆迁移（旧目录保留：{}）", target, legacy);
                return;
            }
            Files.createDirectories(target);
            int moved = 0;
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    if (!f.getFileName().toString().endsWith(".json")) continue;
                    Path dest = target.resolve(f.getFileName());
                    if (Files.exists(dest)) continue;           // 不覆盖
                    Files.move(f, dest);
                    moved++;
                }
            }
            LOG.info("[memory] 旧诊断记忆迁移 {} 个文件：{} → {}（归入 {} 账户）",
                moved, legacy, target, DiagnosisMemories.LEGACY_ACCOUNT);
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("[memory] 旧诊断记忆迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }
}
