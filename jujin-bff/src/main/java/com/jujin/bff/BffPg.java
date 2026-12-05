package com.jujin.bff;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/** BFF PostgreSQL 连接与最小 schema 初始化；每操作短连接，事务由各 store 控制。 */
final class BffPg implements AutoCloseable {

    private final String url;
    private final String username;
    private final String password;

    BffPg(String url, String username, String password) throws IOException {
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

    Connection open() throws SQLException {
        return DriverManager.getConnection(url, username, password);
    }

    private record Migration(int version, String[] statements) {}

    private static final String MIGRATION_ROOT = "db/schema/bff";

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
            out.add(new Migration(version, splitStatements(sql)));
        }
        out.sort(Comparator.comparingInt(Migration::version));
        return out;
    }

    private static final Pattern MIGRATION_FILE = Pattern.compile("V(\\d+)__[A-Za-z0-9_-]+\\.sql");

    private static String readResource(String path) throws IOException {
        try (InputStream in = BffPg.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("找不到 BFF 迁移资源: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** SQL 文件内的分号拆分；忽略单引号、双引号和注释中的分号。 */
    static String[] splitStatements(String sql) throws IOException {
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
    void migrate() throws IOException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS bff_schema_version (" +
                        "version INT PRIMARY KEY," +
                        "applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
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
                for (Migration m : loadMigrations()) {
                    if (m.version() <= current) continue;
                    try (Statement s = c.createStatement()) {
                        for (String sql : m.statements()) s.execute(sql);
                    }
                    try (var ps = c.prepareStatement(
                        "INSERT INTO bff_schema_version(version) VALUES (?)")) {
                        ps.setInt(1, m.version());
                        ps.executeUpdate();
                    }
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

    /** 兼容旧调用；等价于 migrate()。 */
    void initSchema() throws IOException {
        migrate();
    }

    @Override public void close() { }
}
