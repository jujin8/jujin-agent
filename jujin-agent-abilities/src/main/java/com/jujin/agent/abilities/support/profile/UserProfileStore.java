package com.jujin.agent.abilities.support.profile;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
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
import java.util.regex.Pattern;

/**
 * 投资者画像存储 - 持久化用户画像到本地文件
 *
 * <p>存储位置: ~/.jujin-agent/profiles/{userId}.json，顶层 {@code "v": 1} 记录格式版本。
 */
public final class UserProfileStore implements UserProfilePort {

    private static final Logger LOG = LoggerFactory.getLogger(UserProfileStore.class);

    /** 画像文件格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    /**
     * userId 白名单 — 仅允许字母/数字/点/下划线/短横线。
     * 字符集不含路径分隔符（/ 与 \），从根上杜绝路径穿越；
     * 不以点开头（避免隐藏文件）、长度 1-64。
     */
    private static final Pattern USER_ID_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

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

    /** 校验 userId 是否合法（白名单 + 不以点开头）。 */
    public static boolean isValidUserId(String userId) {
        return userId != null && USER_ID_PATTERN.matcher(userId).matches();
    }

    /**
     * 解析 userId 对应的画像文件路径。
     * 非法 userId 返回 null（调用方按"不存在"处理），绝不拼接进路径。
     */
    private Path profileFile(String userId) {
        if (!isValidUserId(userId)) {
            LOG.warn("Rejecting invalid userId in profile path: {}", userId);
            return null;
        }
        Path file = profilesDir.resolve(userId).resolve("profile.json").normalize();
        // 纵深防御：即使白名单被绕过（如未来新增合法字符），也确保文件仍位于 profiles 目录内
        if (!file.startsWith(profilesDir)) {
            LOG.warn("Rejecting userId escaping profiles dir: {}", userId);
            return null;
        }
        return file;
    }

    /**
     * 保存画像
     */
    @Override
    public void save(InvestorProfile profile) {
        if (!profile.isValid()) {
            LOG.warn("Invalid profile, skipping save: {}", profile);
            return;
        }
        Path file = profileFile(profile.userId());
        if (file == null) return;
        // 父目录必须先建：画像现在落在 accounts/<id>/profile.json，
        // 全新账户第一次设置时该目录还不存在（同类坑：账户库、公开库各踩过一次）
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException e) {
            LOG.warn("建账户画像目录失败 {}: {}", file.getParent(), e.getMessage());
            return;
        }
        try {
            String json = JsonUtils.stringify(profile);
            var obj = JsonUtils.parseObject(json);
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            Files.writeString(file, JsonUtils.stringify(obj));
            LOG.info("Profile saved for user: {}", profile.userId());
        } catch (IOException e) {
            LOG.error("Failed to save profile for {}: {}", profile.userId(), e.getMessage(), e);
        }
    }

    /**
     * 加载画像
     */
    @Override
    public Optional<InvestorProfile> load(String userId) {
        Path file = profileFile(userId);
        if (file == null || !Files.exists(file)) {
            LOG.debug("Profile not found for user: {}", userId);
            return Optional.empty();
        }

        try {
            String json = Files.readString(file);
            // JsonUtils.parse返回JsonObject，需要手动转换
            var jsonObj = JsonUtils.parse(json);
            InvestorProfile profile = parseProfile(jsonObj);
            LOG.info("Profile loaded for user: {}", userId);
            return Optional.of(profile);
        } catch (IOException e) {
            LOG.error("Failed to load profile for {}: {}", userId, e.getMessage(), e);
            return Optional.empty();
        } catch (RuntimeException e) {
            // 损坏/非 schema JSON（缺字段、非法枚举、坏日期）— 不阻塞该用户，记日志按"无画像"处理
            LOG.warn("Corrupted profile file for {} ({}): {}", userId, e.getClass().getSimpleName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 从JsonObject解析InvestorProfile
     */
    public static InvestorProfile parseProfile(Object jsonObj) {
        if (!(jsonObj instanceof com.jujin.freeway.commons.json.JsonObject)) {
            throw new IllegalArgumentException("Expected JsonObject, got: " + jsonObj.getClass());
        }

        var json = (com.jujin.freeway.commons.json.JsonObject) jsonObj;

        // **所有字段都可缺**：画像是部分更新语义（用户可能只设了风险，没填资金）。
        // 原实现直接 `.toString()`，缺任一字段就 NPE → 走"文件损坏"分支 → 画像读不回来。
        String userId = text(json, "userId");
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("profile 缺 userId");
        }
        return new InvestorProfile(
            userId,
            enumOrNull(InvestorProfile.RiskTolerance.class, text(json, "riskTolerance")),
            enumOrNull(InvestorProfile.InvestmentHorizon.class, text(json, "horizon")),
            styleOrNull(text(json, "style")),
            decimalOrNull(text(json, "totalCapital")),
            decimalOrNull(text(json, "maxSinglePosition")),
            dateOrNull(text(json, "createdAt")),
            dateOrNull(text(json, "updatedAt"))
        );
    }

    /** 取字符串；缺字段或 JSON null 都返回 null。 */
    private static String text(com.jujin.freeway.commons.json.JsonObject json, String key) {
        Object v = json.get(key);
        if (v == null) return null;
        String s = String.valueOf(v);
        return s.isBlank() || "null".equals(s) ? null : s;
    }

    private static <E extends Enum<E>> E enumOrNull(Class<E> type, String raw) {
        if (raw == null) return null;
        try {
            return Enum.valueOf(type, raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知枚举值 " + type.getSimpleName() + ": " + raw, e);
        }
    }

    private static InvestorProfile.InvestmentStyle styleOrNull(String raw) {
        if (raw == null) return null;
        // 兼容旧画像：曾用的 BALANCED（均衡）已重命名为 TREND（趋势）
        if ("BALANCED".equals(raw)) return InvestorProfile.InvestmentStyle.TREND;
        return enumOrNull(InvestorProfile.InvestmentStyle.class, raw);
    }

    private static BigDecimal decimalOrNull(String raw) {
        if (raw == null) return null;
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("非法数值: " + raw, e);
        }
    }

    private static LocalDateTime dateOrNull(String raw) {
        if (raw == null) return null;
        try {
            return LocalDateTime.parse(raw);
        } catch (RuntimeException e) {
            return null;   // 时间戳坏了不值得让整条画像作废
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
