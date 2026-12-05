package com.jujin.bff;

import java.io.IOException;

/** BFF 运行时存储装配；所有状态使用 PostgreSQL。 */
final class BffStorageFactory {

    record Stores(BffUserStorePort users, BffWalletStorePort wallets,
                  BffBillStorePort bills, BffTopupStorePort topups,
                  BffRefreshTokenStorePort refresh, BffLoginRateLimiterPort loginRate,
                  BffReadinessPort readiness, AutoCloseable closeable) {}

    private BffStorageFactory() {}

    static Stores create(BffApplication.Config config) throws IOException {
        var pg = new BffPg(config.dbUrl(), config.dbUser(), config.dbPassword());
        pg.migrate();
        return new Stores(new PostgresBffUserStore(pg),
            new PostgresBffWalletStore(pg), new PostgresBffBillStore(pg),
            new PostgresBffTopupStore(pg),
            new PostgresBffRefreshTokenStore(pg, config.refreshTokenTtlSeconds()),
            new PostgresBffLoginRateLimiter(pg, config.loginRateLimitPerMinute()),
            new PostgresBffReadiness(pg), pg);
    }
}
