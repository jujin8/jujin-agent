package com.jujin.agent.local.storage.account;

import com.jujin.agent.account.port.AlertStorePort;
import com.jujin.agent.account.service.AlertJson;
import com.jujin.agent.account.model.Alert;

import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地预警存储：{@code accounts/<id>/alerts.json}。
 *
 * <p>运行时不再搬迁旧全局 {@code store/alerts.json}；旧文件保留原处。
 */
public final class FileAlertStore implements AlertStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(FileAlertStore.class);

    private final Path home;
    private final java.util.concurrent.ConcurrentHashMap<String, Object> locks =
        new java.util.concurrent.ConcurrentHashMap<>();

    @Inject
    public FileAlertStore(@Inject("homeDir") Path home) {
        this.home = home;
    }

    @Override
    public List<Alert> update(String accountId, java.util.function.UnaryOperator<List<Alert>> mutate) {
        Object lock = locks.computeIfAbsent(accountId == null ? "" : accountId, k -> new Object());
        synchronized (lock) {
            List<Alert> next = mutate.apply(new ArrayList<>(load(accountId)));
            save(accountId, next);
            return next;
        }
    }

    @Override
    public List<Alert> load(String accountId) {
        Path file = fileOf(accountId);
        if (!Files.exists(file)) return new ArrayList<>();
        try {
            return AlertJson.fromJson(Files.readString(file));
        } catch (Exception e) {
            LOG.warn("Failed to load alerts for {}: {}", accountId, e.getMessage());
            return new ArrayList<>();
        }
    }

    @Override
    public void save(String accountId, List<Alert> alerts) {
        Path file = fileOf(accountId);
        try {
            Files.createDirectories(file.getParent());
            AtomicFile.writeString(file, AlertJson.toJson(alerts));
        } catch (IOException e) {
            LOG.error("[alerts] 保存 {} 失败：{}", accountId, e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(
                "alerts:" + accountId, "预警保存失败", e);
        }
    }

    @Override
    public List<String> accounts() {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (var s = Files.list(root)) {
            s.filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .filter(StoragePaths::isValidAccountId)
                .sorted()
                .forEach(out::add);
        } catch (IOException e) {
            LOG.warn("[alerts] 列账户目录失败：{}", e.getMessage());
        }
        return out;
    }

    private Path fileOf(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("预警必须指定账户（否则 A 的预警会推给 B）");
        }
        return home.resolve(StoragePaths.accountAlerts(accountId));
    }
}
