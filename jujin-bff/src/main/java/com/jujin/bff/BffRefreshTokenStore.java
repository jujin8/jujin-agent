package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Refresh token 存储：文件里只保存 token 的 SHA-256，不保存明文；轮换时删除旧哈希。
 *
 * <p>单 BFF 进程文件实现，重启保留；多副本部署应替换为共享存储（Redis/PG）并保持
 * 同一轮换语义。
 */
final class BffRefreshTokenStore {

    record Session(String userId, String accountId, long expiresAtEpochSeconds) {}
    record Rotated(Session session, String newToken) {}

    private final Path file;
    private final long ttlSeconds;
    private final Map<String, Session> tokens = new LinkedHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();

    BffRefreshTokenStore(Path file, long ttlSeconds) throws IOException {
        this.file = file;
        this.ttlSeconds = Math.max(60, ttlSeconds);
        load();
    }

    synchronized String issue(String userId, String accountId) throws IOException {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        tokens.put(hash(token), new Session(userId, accountId,
            Instant.now().getEpochSecond() + ttlSeconds));
        save();
        return token;
    }

    /** 消费旧 token 并签发新 token；无效/过期返回 null。 */
    synchronized Rotated rotate(String rawToken) throws IOException {
        if (rawToken == null || rawToken.isBlank()) return null;
        Session old = tokens.remove(hash(rawToken));
        if (old == null || old.expiresAtEpochSeconds() <= Instant.now().getEpochSecond()) {
            save();
            return null;
        }
        return new Rotated(old, issue(old.userId(), old.accountId()));
    }

    synchronized boolean revoke(String rawToken) throws IOException {
        if (rawToken == null || rawToken.isBlank()) return false;
        boolean removed = tokens.remove(hash(rawToken)) != null;
        if (removed) save();
        return removed;
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) return;
        var properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        long now = Instant.now().getEpochSecond();
        for (String key : properties.stringPropertyNames()) {
            if (!key.startsWith("token.") || !key.endsWith(".userId")) continue;
            String hash = key.substring("token.".length(), key.length() - ".userId".length());
            String user = properties.getProperty(key, "");
            String account = properties.getProperty("token." + hash + ".accountId", "");
            long expires = Long.parseLong(properties.getProperty(
                "token." + hash + ".expiresAt", "0"));
            if (expires > now) tokens.put(hash, new Session(user, account, expires));
        }
    }

    private void save() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        long now = Instant.now().getEpochSecond();
        var properties = new Properties();
        tokens.entrySet().removeIf(e -> e.getValue().expiresAtEpochSeconds() <= now);
        for (var e : tokens.entrySet()) {
            properties.setProperty("token." + e.getKey() + ".userId", e.getValue().userId());
            properties.setProperty("token." + e.getKey() + ".accountId", e.getValue().accountId());
            properties.setProperty("token." + e.getKey() + ".expiresAt",
                Long.toString(e.getValue().expiresAtEpochSeconds()));
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            properties.store(writer, "jujin-bff refresh tokens (hashed)");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算 refresh token 哈希", e);
        }
    }
}
