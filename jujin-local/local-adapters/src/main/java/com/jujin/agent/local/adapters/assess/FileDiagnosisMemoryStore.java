package com.jujin.agent.local.adapters.assess;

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
 * <p>运行时不再搬迁旧位置/旧文件名；记忆的 TTL/轮转/反思仍由
 * {@link DiagnosisMemory} 处理。
 */
public final class FileDiagnosisMemoryStore implements DiagnosisMemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileDiagnosisMemoryStore.class);

    private final Path home;
    private final Clock clock;

    @Inject
    public FileDiagnosisMemoryStore(@Inject("homeDir") Path home, Clock clock) {
        this.home = home;
        this.clock = clock;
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
        return new MemoryFileIO(dir, clock);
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
}
