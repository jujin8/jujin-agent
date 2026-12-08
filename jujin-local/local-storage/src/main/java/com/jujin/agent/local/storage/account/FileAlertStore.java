package com.jujin.agent.local.storage.account;

import com.jujin.agent.account.port.AlertStorePort;
import com.jujin.agent.account.service.AlertService;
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
 * <p>旧全局 {@code store/alerts.json} 首次启动时归入 {@code local}，目标已存在则跳过。
 */
public final class FileAlertStore implements AlertStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(FileAlertStore.class);

    private final Path home;

    @Inject
    public FileAlertStore(@Inject("homeDir") Path home) {
        this.home = home;
        migrateLegacyOnce();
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
            LOG.warn("[alerts] 保存 {} 失败：{}", accountId, e.getMessage());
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

    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.STORE_ALERTS);
        if (!Files.exists(legacy)) return;
        Path target = fileOf(AlertService.LEGACY_ACCOUNT);
        try {
            if (Files.exists(target)) {
                LOG.info("[alerts] {} 已存在，跳过旧预警迁移（旧文件保留：{}）", target, legacy);
                return;
            }
            Files.createDirectories(target.getParent());
            Files.move(legacy, target);
            LOG.info("[alerts] 旧预警迁移：{} → {}（归入 {} 账户）", legacy, target,
                AlertService.LEGACY_ACCOUNT);
        } catch (IOException e) {
            LOG.warn("[alerts] 旧预警迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }
}
