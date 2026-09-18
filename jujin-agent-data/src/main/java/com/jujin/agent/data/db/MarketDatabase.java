package com.jujin.agent.data.db;

import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;

/**
 * 回测快照库（store/market.mv.db）— 与主库分文件、同配置命名空间。
 *
 * <p>lazy provider：连接池在首次 {@code container.get(MarketDatabase.class)} 时才建立，
 * 配置读<b>框架级联</b>（SymbolSource — sysprop > env > config 文件 tier，热重载一致）。
 * 旧形态在 AppModule.bind() 用 ConfigBootstrap 手造链急切建池：看不见文件 tier
 * （主库读到的 {@code freeway.db.password} 这里读不到，"两库统一受控"对文件层是假的），
 * 且 warmUp 预连接与启动期 SHUTDOWN COMPACT 撞车。</p>
 *
 * <p>生命周期：{@link #close()} 随容器 shutdown 关闭自持的池 — 旧形态把库
 * contribute 给 DatabaseHub 后无人 close（named DB 不在框架关闭清单）。</p>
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
    private static final SymbolSpec<Duration> POOL_CONN_TIMEOUT =
        SymbolSpec.of("freeway.db.pool.connection-timeout", Duration.class,
            Duration.ofSeconds(30), MarketDatabase::parseDuration);

    private final Database db;

    public MarketDatabase(Container container) {
        SymbolSource s = container.get(SymbolSource.class);
        PoolConfig config = PoolConfig.defaults(
                MarketDailyStore.jdbcUrl(StoragePaths.ROOT),
                s.resolve(USERNAME),
                s.resolve(PASSWORD))
            .withMaxSize(s.resolve(POOL_MAX_SIZE))
            .withMinIdle(s.resolve(POOL_MIN_IDLE))
            .withConnectionTimeout(s.resolve(POOL_CONN_TIMEOUT));
        this.db = DatabaseBuilder.from(config).build();
    }

    public Database db() { return db; }

    @Override
    public void close() {
        db.close();
    }

    /** 时长解析 — 支持 30s/30（秒）、2m/1h/1d、ISO-8601（PT30S）。 */
    static Duration parseDuration(String raw) {
        String v = raw.strip();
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
        throw new IllegalArgumentException("无法解析时长: '" + raw + "'");
    }
}
