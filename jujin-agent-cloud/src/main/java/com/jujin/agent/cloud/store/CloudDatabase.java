package com.jujin.agent.cloud.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.migration.MigrationRunner;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;

/**
 * cloud 的 Postgres 连接池 —— 共享 schema，所有表带 account_id。
 *
 * <p>连接池参数走框架 SymbolSource（sysprop > env > config），与本地 SQLite 的
 * {@code freeway.db.pool.*} 分开命名，避免云端误读本地默认值。启动时只做一次
 * schema 迁移（`_migrations_cloud` 独立账本），不做任何业务读写。
 */
public final class CloudDatabase implements AutoCloseable {

    private static final SymbolSpec<String> URL =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.URL, String.class, "");
    private static final SymbolSpec<String> USER =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.USERNAME, String.class, "postgres");
    private static final SymbolSpec<String> PASSWORD =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.PASSWORD, String.class, "");
    private static final SymbolSpec<Integer> MAX =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.POOL_MAX, Integer.class, 20);
    private static final SymbolSpec<Integer> MIN =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.POOL_MIN, Integer.class, 2);
    private static final SymbolSpec<Duration> TIMEOUT =
        SymbolSpec.of(com.jujin.agent.cloud.CloudPostgresConfig.POOL_TIMEOUT, Duration.class,
            Duration.ofSeconds(30), CloudDatabase::parseDuration);

    private final Database db;

    @Inject
    public CloudDatabase(com.jujin.freeway.ioc.symbol.SymbolSource symbols) {
        String url = symbols.resolve(URL);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                "cloud 缺少 agent.cloud.postgres.url（JJ_CLOUD_POSTGRES_URL），拒绝使用本地存储");
        }
        var pool = PoolConfig.defaults(url.strip(), symbols.resolve(USER), symbols.resolve(PASSWORD))
            .withMaxSize(Math.max(1, symbols.resolve(MAX)))
            .withMinIdle(Math.max(0, symbols.resolve(MIN)))
            .withConnectionTimeout(symbols.resolve(TIMEOUT));
        this.db = Database.create(pool);
        int applied = new MigrationRunner(db, MigrationRunner.Options.defaults()
            .withPath("db/schema/cloud/")
            .withTable("_migrations_cloud")).run();
        if (applied > 0) {
            org.slf4j.LoggerFactory.getLogger(CloudDatabase.class)
                .info("[cloud] 应用 {} 个 Postgres 迁移", applied);
        }
    }

    public Database db() {
        return db;
    }

    @Override
    public void close() {
        db.close();
    }

    static Duration parseDuration(String raw) {
        String v = raw == null ? "30s" : raw.strip();
        try {
            return Duration.parse(v);
        } catch (Exception ignored) {
        }
        var m = java.util.regex.Pattern.compile("^(\\d+)\\s*([smhd]?)$").matcher(v);
        if (m.matches()) {
            long n = Long.parseLong(m.group(1));
            return switch (m.group(2)) {
                case "m" -> Duration.ofMinutes(n);
                case "h" -> Duration.ofHours(n);
                case "d" -> Duration.ofDays(n);
                default -> Duration.ofSeconds(n);
            };
        }
        throw new IllegalArgumentException("无法解析 agent.cloud.postgres.pool.connection-timeout: " + raw);
    }
}
