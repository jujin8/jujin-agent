package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.config.CloudPostgresConfig;


import com.jujin.freeway.db.BatchQuery;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.ExecuteResult;
import com.jujin.freeway.db.IsolationLevel;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.PoolStats;
import com.jujin.freeway.db.Query;
import com.jujin.freeway.db.Sql;
import com.jujin.freeway.db.Transactional;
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
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.URL, String.class, "");
    private static final SymbolSpec<String> USER =
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.USERNAME, String.class, "postgres");
    private static final SymbolSpec<String> PASSWORD =
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.PASSWORD, String.class, "");
    private static final SymbolSpec<Integer> MAX =
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.POOL_MAX, Integer.class, 20);
    private static final SymbolSpec<Integer> MIN =
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.POOL_MIN, Integer.class, 2);
    private static final SymbolSpec<Duration> TIMEOUT =
        SymbolSpec.of(com.jujin.agent.cloud.config.CloudPostgresConfig.POOL_TIMEOUT, Duration.class,
            Duration.ofSeconds(30),
            v -> com.jujin.agent.config.DurationParser.parse(
                v, com.jujin.agent.cloud.config.CloudPostgresConfig.POOL_TIMEOUT));

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(CloudDatabase.class);

    private final Database db;
    private final Database exposed;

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
        // Freeway 的 Database.transaction 是线程绑定且事务期间拒绝其他线程访问同一实例；
        // 共享 CloudDatabase 上直接开事务会让并发 HTTP/runner 请求随机报 foreign transaction。
        // 事务走独立单连接 Database + ThreadLocal 重定向，事务内仍经本对象访问同一 txDb。
        this.exposed = new IsolatedTransactionDatabase(db,
            pool.withMinIdle(0).withMaxSize(1));
        int applied = new MigrationRunner(db, MigrationRunner.Options.defaults()
            .withPath("db/schema/cloud/")
            .withTable("_migrations_cloud")).run();
        if (applied > 0) {
            org.slf4j.LoggerFactory.getLogger(CloudDatabase.class)
                .info("[cloud] 应用 {} 个 Postgres 迁移", applied);
        }
    }

    public Database db() {
        return exposed;
    }

    @Override
    public void close() {
        exposed.close();
    }

    /**
     * 共享连接池上的事务隔离视图：普通查询走共享 Database；{@code transaction(...)}
     * 为当前线程创建独立单连接 Database 并绑定到 ThreadLocal，事务内所有 query/execute
     * 自动落到该连接，其他线程不受事务窗口影响。
     */
    private static final class IsolatedTransactionDatabase implements Database {
        private final Database shared;
        private final PoolConfig txConfig;
        private final ThreadLocal<Database> current = new ThreadLocal<>();

        IsolatedTransactionDatabase(Database shared, PoolConfig txConfig) {
            this.shared = shared;
            this.txConfig = txConfig;
        }

        private Database active() {
            var tx = current.get();
            return tx != null ? tx : shared;
        }

        @Override public com.jujin.freeway.db.dialect.Dialect dialect() {
            return shared.dialect();
        }

        @Override public Query query(String sql, Object... params) {
            return active().query(sql, params);
        }

        @Override public ExecuteResult execute(String sql, Object... params) {
            return active().execute(sql, params);
        }

        @Override public BatchQuery batch(String sql) {
            return active().batch(sql);
        }

        @Override public void transaction(Transactional work) {
            var existing = current.get();
            if (existing != null) {
                // 已在事务中：直接加入外层事务，不能再次调用 Freeway transaction（会抛 Nested）。
                runJoined(work);
                return;
            }
            Database tx = Database.create(txConfig);
            current.set(tx);
            try {
                tx.transaction(work);
            } finally {
                current.remove();
                try {
                    tx.close();
                } catch (Exception e) {
                    LOG.warn("[cloud] 关闭事务连接失败: {}", e.getMessage());
                }
            }
        }

        @Override public void transaction(IsolationLevel isolation, Transactional work) {
            var existing = current.get();
            if (existing != null) {
                runJoined(work);
                return;
            }
            Database tx = Database.create(txConfig);
            current.set(tx);
            try {
                tx.transaction(isolation, work);
            } finally {
                current.remove();
                try {
                    tx.close();
                } catch (Exception e) {
                    LOG.warn("[cloud] 关闭事务连接失败: {}", e.getMessage());
                }
            }
        }

        private static void runJoined(Transactional work) {
            try {
                work.run();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override public boolean inTransaction() {
            return active().inTransaction();
        }

        @Override public boolean ping() {
            return shared.ping();
        }

        @Override public PoolStats stats() {
            return shared.stats();
        }

        @Override public void close() {
            shared.close();
        }
    }
}
