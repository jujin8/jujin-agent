package com.jujin.agent.local.adapters.profile;

import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.account.profile.UserProfileCodec;
import com.jujin.agent.account.profile.UserProfilePort;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 投资者画像存储 - 持久化用户画像到本地文件
 *
 * <p>存储位置: ~/.jujin-agent/profiles/{userId}.json，顶层 {@code "v": 1} 记录格式版本。
 */
public final class UserProfileStore implements UserProfilePort {

    private static final Logger LOG = LoggerFactory.getLogger(UserProfileStore.class);

    /**
     * userId 白名单 — 仅允许字母/数字/点/下划线/短横线。
     * 字符集不含路径分隔符（/ 与 \），从根上杜绝路径穿越；
     * 不以点开头（避免隐藏文件）、长度 1-64。
     */
    private final Path profilesDir;

    public UserProfileStore(@Inject("homeDir") Path homeDir) {
        // 画像属于账户私有：accounts/<id>/profile.json（原 store/profiles/<id>.json 与 accounts 平行，是两条私有路径）
        this.profilesDir = homeDir.resolve(StoragePaths.ACCOUNTS_DIR);
        try {
            Files.createDirectories(this.profilesDir);
        } catch (IOException e) {
            LOG.warn("Failed to create profiles directory: {}", e.getMessage());
        }
    }

    private Path profileFile(String userId) {
        if (!UserProfileCodec.isValidUserId(userId)) {
            LOG.warn("Rejecting invalid userId in profile path: {}", userId);
            return null;
        }
        Path file = profilesDir.resolve(userId).resolve("profile.json").normalize();
        if (!file.startsWith(profilesDir)) {
            LOG.warn("Rejecting userId escaping profiles dir: {}", userId);
            return null;
        }
        return file;
    }

    @Override
    public void save(InvestorProfile profile) {
        if (!profile.isValid()) {
            LOG.warn("Invalid profile, skipping save: {}", profile);
            return;
        }
        Path file = profileFile(profile.userId());
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            LOG.warn("建账户画像目录失败 {}: {}", file.getParent(), e.getMessage());
            return;
        }
        try {
            var obj = JsonUtils.parseObject(JsonUtils.toJson(profile));
            StoreFormat.putVersion(obj, UserProfileCodec.FORMAT_VERSION);
            // 原子写：临时文件 + ATOMIC_MOVE；并发读不会看到半截 JSON，失败不留垃圾。
            AtomicFile.writeString(file, JsonUtils.toJson(obj));
            LOG.info("Profile saved for user: {}", profile.userId());
        } catch (IOException e) {
            LOG.error("Failed to save profile for {}: {}", profile.userId(), e.getMessage(), e);
        }
    }

    @Override
    public Optional<InvestorProfile> load(String userId) {
        Path file = profileFile(userId);
        if (file == null || !Files.exists(file)) return Optional.empty();
        try {
            var profile = UserProfileCodec.parseProfile(JsonUtils.parse(Files.readString(file)));
            return Optional.of(profile);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Corrupted profile file for {} ({}): {}", userId,
                e.getClass().getSimpleName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 删除画像
     */
    @Override
    public boolean delete(String userId) {
        Path file = profileFile(userId);
        if (file == null) return false;
        try {
            boolean deleted = Files.deleteIfExists(file);
            if (deleted) {
                LOG.info("Profile deleted for user: {}", userId);
            }
            return deleted;
        } catch (IOException e) {
            LOG.error("Failed to delete profile for {}: {}", userId, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 检查画像是否存在
     */
    @Override
    public boolean exists(String userId) {
        Path file = profileFile(userId);
        return file != null && Files.exists(file);
    }
}
