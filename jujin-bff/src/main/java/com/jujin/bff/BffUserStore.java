package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * BFF 用户目录：本地 properties 文件，密码只存 PBKDF2 哈希。
 *
 * <p>生产环境可由运维/注册服务写入同一个文件，再滚动重启；当前 BFF 不提供公开注册。
 * 空库 + {@code BFF_BOOTSTRAP_USER/BFF_BOOTSTRAP_PASSWORD} 时创建一个引导账户，
 * 仅用于本地首次启动。
 */
final class BffUserStore {

    record User(String userId, String accountId, String username, String passwordHash) {}

    private final Path file;
    private final Map<String, User> users = new LinkedHashMap<>();
    private static final String DUMMY_HASH = BffPassword.hash("dummy-password");

    BffUserStore(Path file) throws IOException {
        this.file = file;
        load();
        bootstrapIfEmpty();
    }

    synchronized User authenticate(String username, String password) {
        User user = users.get(username == null ? "" : username);
        if (user == null) {
            BffPassword.matches(password, DUMMY_HASH); // 保持相近的计算成本，避免用户名枚举时序
            return null;
        }
        return BffPassword.matches(password, user.passwordHash()) ? user : null;
    }

    synchronized void add(String username, String userId, String accountId, String password)
            throws IOException {
        users.put(username, new User(userId, accountId, username, BffPassword.hash(password)));
        save();
    }

    synchronized User findByUserId(String userId) {
        if (userId == null || userId.isBlank()) return null;
        return users.values().stream()
            .filter(u -> userId.equals(u.userId())).findFirst().orElse(null);
    }

    synchronized int size() { return users.size(); }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) return;
        var properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        int count = Integer.parseInt(properties.getProperty("users", "0"));
        for (int i = 0; i < count; i++) {
            String username = properties.getProperty("user." + i + ".username", "").strip();
            String userId = properties.getProperty("user." + i + ".userId", "").strip();
            String accountId = properties.getProperty("user." + i + ".accountId", "").strip();
            String password = properties.getProperty("user." + i + ".password", "").strip();
            if (!username.isBlank() && !userId.isBlank() && !accountId.isBlank()
                    && !password.isBlank()) {
                users.put(username, new User(userId, accountId, username, password));
            }
        }
    }

    private void bootstrapIfEmpty() throws IOException {
        if (!users.isEmpty()) return;
        String username = System.getenv("BFF_BOOTSTRAP_USER");
        String password = System.getenv("BFF_BOOTSTRAP_PASSWORD");
        if (username == null || username.isBlank() || password == null || password.isBlank()) return;
        String account = System.getenv().getOrDefault("BFF_BOOTSTRAP_ACCOUNT", username);
        add(username.strip(), "user-" + username.strip(), account.strip(), password);
    }

    private void save() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        var properties = new Properties();
        properties.setProperty("users", Integer.toString(users.size()));
        int i = 0;
        for (User user : users.values()) {
            properties.setProperty("user." + i + ".username", user.username());
            properties.setProperty("user." + i + ".userId", user.userId());
            properties.setProperty("user." + i + ".accountId", user.accountId());
            properties.setProperty("user." + i + ".password", user.passwordHash());
            i++;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            properties.store(writer, "jujin-bff users; password is pbkdf2 hash");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
