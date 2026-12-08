package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.DurationParser;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;

/**
 * 回测快照库（公开数据根下的 {@code quote.db}）— 与账户库分文件、同配置命名空间。
 *
 * <p>lazy provider：连接池在首次 {@code container.get(MarketDatabase.class)} 时才建立，
 * 配置读<b>框架级联</b>（SymbolSource — sysprop > env > config 文件 tier，热重载一致）。
 * 旧形态在 AppModule.bind() 用 ConfigBootstrap 手造链急切建池：看不见文件 tier
 * （主库读到的 {@code freeway.db.password} 这里读不到，"两库统一受控"对文件层是假的），
 * 且 warmUp 预连接与启动期维护（旧版为 H2 的 SHUTDOWN COMPACT）撞车。</p>
 *
 * <p>生命周期：{@link #close()} 随容器 shutdown 关闭自持的池 — 旧形态把库
 * contribute 给 DatabaseCatalog 后无人 close（named DB 不在框架关闭清单）。</p>
 */
public final class MarketDatabase implements AutoCloseable {

    /** 凭据/池参数与主库共用 freeway.db.* 键（框架 DbModule 同源读取，一键一型）。 */
    private static final SymbolSpec<String> USERNAME =
        SymbolSpec.of("freeway.db.username", String.class, "sa");
    private static final SymbolSpec<String> PASSWORD =
        SymbolSpec.of("freeway.db.password", String.class, "");
    private static final SymbolSpec<Integer> POOL_MAX_SIZE =
        SymbolSpec.of("freeway.db.pool.max-size", Integer.class, 20);
    private static final SymbolSpec<Integer> POOL_MIN_IDLE =
        SymbolSpec.of("freeway.db.pool.min-idle", Integer.class, 2);
    private static final String POOL_CONN_TIMEOUT_KEY = "freeway.db.pool.connection-timeout";
    private static final SymbolSpec<Duration> POOL_CONN_TIMEOUT =
        SymbolSpec.of(POOL_CONN_TIMEOUT_KEY, Duration.class,
            Duration.ofSeconds(30), v -> DurationParser.parse(v, POOL_CONN_TIMEOUT_KEY));

    private final Database db;

    public MarketDatabase(Container container) {
        SymbolSource s = container.get(SymbolSource.class);
        PoolConfig config = PoolConfig.defaults(
                MarketDailyStore.jdbcUrl(StoragePaths.data()),
                s.resolve(USERNAME),
                s.resolve(PASSWORD))
            .withMaxSize(s.resolve(POOL_MAX_SIZE))
            .withMinIdle(s.resolve(POOL_MIN_IDLE))
            .withConnectionTimeout(s.resolve(POOL_CONN_TIMEOUT));
        this.db = Database.create(config);
    }

    public Database db() { return db; }

    @Override
    public void close() {
        db.close();
    }
}
