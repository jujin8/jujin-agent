package com.jujin.bff.storage.postgres;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** BFF PostgreSQL 连接与最小 schema 初始化；每操作短连接，事务由各 store 控制。 */
public final class BffPostgres implements AutoCloseable {

    private final String url;
    private final String username;
    private final String password;

    public BffPostgres(String url, String username, String password) throws IOException {
        if (url == null || url.isBlank()) throw new IOException("BFF_DB_URL 未配置");
        this.url = url;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new IOException("缺少 PostgreSQL JDBC 驱动", e);
        }
    }

    public Connection open() throws SQLException {
        return DriverManager.getConnection(url, username, password);
    }

    private record Migration(int version, String checksum, String[] statements) {}

    private static final String MIGRATION_ROOT = "db/schema/bff";

    /**
     * 当前唯一 baseline。V1–V8 已合并删除；已有 V5/V9 数据库升级时，
     * V9 baseline 负责补列/补表，账本只保留 V9。
     */
    private static final int BASELINE_VERSION = 9;

    /**
     * 迁移文件清单由 resources 下的 migrations.txt 显式列出；不扫描 classpath 目录，
     * 因为打包成 jar 后目录枚举不可靠。
     */
    private static List<Migration> loadMigrations() throws IOException {
        String manifest = readResource(MIGRATION_ROOT + "/migrations.txt");
        var out = new ArrayList<Migration>();
        var versions = new HashSet<Integer>();
        for (String raw : manifest.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            var matcher = MIGRATION_FILE.matcher(line);
            if (!matcher.matches()) {
                throw new IOException("非法 BFF 迁移文件名: " + line);
            }
            int version = Integer.parseInt(matcher.group(1));
            if (!versions.add(version)) {
                throw new IOException("重复 BFF 迁移版本: " + version);
            }
            String sql = readResource(MIGRATION_ROOT + "/" + line);
            out.add(new Migration(version, sha256(sql), splitStatements(sql)));
        }
        out.sort(Comparator.comparingInt(Migration::version));
        return out;
    }

    private static final Pattern MIGRATION_FILE = Pattern.compile("V(\\d+)__[A-Za-z0-9_-]+\\.sql");

    private static String sha256(String value) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("当前 JVM 不支持 SHA-256", e);
        }
    }

    private static String readResource(String path) throws IOException {
        try (InputStream in = BffPostgres.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("找不到 BFF 迁移资源: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** SQL 文件内的分号拆分；忽略单引号、双引号和注释中的分号。 */
    public static String[] splitStatements(String sql) throws IOException {
        var out = new ArrayList<String>();
        var current = new StringBuilder();
        boolean single = false, doubleQuote = false, lineComment = false, blockComment = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (lineComment) {
                current.append(ch);
                if (ch == '\n') lineComment = false;
                continue;
            }
            if (blockComment) {
                current.append(ch);
                if (ch == '*' && next == '/') {
                    current.append(next);
                    i++;
                    blockComment = false;
                }
                continue;
            }
            if (!single && !doubleQuote && ch == '-' && next == '-') {
                current.append(ch).append(next);
                i++;
                lineComment = true;
                continue;
            }
            if (!single && !doubleQuote && ch == '/' && next == '*') {
                current.append(ch).append(next);
                i++;
                blockComment = true;
                continue;
            }
            if (ch == '\'' && !doubleQuote) {
                current.append(ch);
                if (single && next == '\'') {
                    current.append(next);
                    i++;
                } else {
                    single = !single;
                }
                continue;
            }
            if (ch == '"' && !single) {
                current.append(ch);
                if (doubleQuote && next == '"') {
                    current.append(next);
                    i++;
                } else {
                    doubleQuote = !doubleQuote;
                }
                continue;
            }
            if (ch == ';' && !single && !doubleQuote) {
                String statement = current.toString().strip();
                if (!statement.isEmpty()) out.add(statement);
                current.setLength(0);
                continue;
            }
            current.append(ch);
        }
        if (single || doubleQuote || blockComment) {
            throw new IOException("BFF 迁移 SQL 引号/注释未闭合");
        }
        String tail = current.toString().strip();
        if (!tail.isEmpty()) out.add(tail);
        return out.toArray(String[]::new);
    }

    /** 版本化迁移：advisory lock 串行化多副本启动，每个版本单事务提交。 */
    public void migrate() throws IOException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                if (!relationExists(c, "bff_schema_version") && relationExists(c, "_migrations")) {
                    throw new IOException("检测到旧独立 BFF 的 _migrations schema；"
                        + "新 BFF 只能迁移 bff_schema_version 体系，请使用新的 schema");
                }
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS bff_schema_version (" +
                        "version INT PRIMARY KEY," +
                        "applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
                    s.execute("ALTER TABLE bff_schema_version " +
                        "ADD COLUMN IF NOT EXISTS checksum TEXT");
                }
                try (var lock = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                    lock.setLong(1, 0x4A554A494EL); // "JUJIN"
                    lock.execute();
                }
                int current;
                try (Statement s = c.createStatement();
                     var rs = s.executeQuery("SELECT COALESCE(MAX(version),0) FROM bff_schema_version")) {
                    rs.next();
                    current = rs.getInt(1);
                }
                Map<Integer, String> appliedChecksums = new LinkedHashMap<>();
                try (Statement s = c.createStatement();
                     var rs = s.executeQuery("SELECT version, checksum FROM bff_schema_version")) {
                    while (rs.next()) appliedChecksums.put(rs.getInt(1), rs.getString(2));
                }
                for (Migration m : loadMigrations()) {
                    if (m.version() <= current) {
                        if (m.version() == BASELINE_VERSION) {
                            // 旧 V9 迁移的 checksum 与新 baseline 不同：V9 是新的
                            // 不可变基线，已有 V9 数据库直接认领新 checksum，不重放 SQL。
                            rememberChecksum(c, m);
                            continue;
                        }
                        String previous = appliedChecksums.get(m.version());
                        if (previous == null) {
                            // 旧账本没有 checksum：首次升级时补齐，之后编辑迁移文件会被拒绝。
                            try (var ps = c.prepareStatement(
                                "UPDATE bff_schema_version SET checksum=? WHERE version=?")) {
                                ps.setString(1, m.checksum());
                                ps.setInt(2, m.version());
                                ps.executeUpdate();
                            }
                        } else if (!previous.equals(m.checksum())) {
                            throw new IOException("BFF 迁移文件已被修改: V" + m.version()
                                + "（已应用 checksum 不匹配）");
                        }
                        continue;
                    }
                    try (Statement s = c.createStatement()) {
                        for (String sql : m.statements()) s.execute(sql);
                    }
                    rememberChecksum(c, m);
                }
                // V9 是唯一基线：升级 V5 或认领旧 V9 后，删掉 V1–V8 的历史账本行。
                try (Statement s = c.createStatement()) {
                    s.execute("DELETE FROM bff_schema_version WHERE version < " + BASELINE_VERSION);
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("执行 BFF 数据库迁移失败", e);
        }
    }

    private static boolean relationExists(Connection c, String name) throws SQLException {
        try (var ps = c.prepareStatement("SELECT to_regclass(?)")) {
            ps.setString(1, name);
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getString(1) != null;
            }
        }
    }

    private static void rememberChecksum(Connection c, Migration m) throws SQLException {
        try (var ps = c.prepareStatement(
            "INSERT INTO bff_schema_version(version, checksum) VALUES (?, ?) "
                + "ON CONFLICT (version) DO UPDATE SET checksum=EXCLUDED.checksum")) {
            ps.setInt(1, m.version());
            ps.setString(2, m.checksum());
            ps.executeUpdate();
        }
    }

    /** 兼容旧调用；等价于 migrate()。 */
    public void initSchema() throws IOException {
        migrate();
    }

    @Override public void close() { }
}
