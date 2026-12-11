package com.jujin.bff.storage;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.port.BffUserStorePort;
import com.jujin.bff.port.BffBillStorePort;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffRefreshTokenStorePort;
import com.jujin.bff.port.BffLoginRateLimiterPort;
import com.jujin.bff.port.BffReadinessPort;
import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.storage.postgres.BffPostgres;
import com.jujin.bff.storage.postgres.BffPostgresUserStore;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;
import com.jujin.bff.storage.postgres.BffPostgresRefreshTokenStore;
import com.jujin.bff.storage.postgres.BffPostgresLoginRateLimiter;
import com.jujin.bff.storage.postgres.BffPostgresReadiness;
import com.jujin.bff.storage.postgres.BffPostgresPaymentEventStore;

import java.io.IOException;

/** BFF 运行时存储装配；所有状态使用 PostgreSQL。 */
public final class BffStorageFactory {

    public record Stores(BffUserStorePort users, BffWalletStorePort wallets,
                  BffBillStorePort bills, BffTopupStorePort topups,
                  BffRefreshTokenStorePort refresh, BffLoginRateLimiterPort loginRate,
                  BffReadinessPort readiness, BffPaymentEventPort paymentEvents,
                  AutoCloseable closeable) {}

    private BffStorageFactory() {}

    public static Stores create(BffApplication.Config config) throws IOException {
        var pg = new BffPostgres(config.dbUrl(), config.dbUser(), config.dbPassword());
        pg.migrate();
        return new Stores(new BffPostgresUserStore(pg),
            new BffPostgresWalletStore(pg), new BffPostgresBillStore(pg),
            new BffPostgresTopupStore(pg),
            new BffPostgresRefreshTokenStore(pg, config.refreshTokenTtlSeconds()),
            new BffPostgresLoginRateLimiter(pg, config.loginRateLimitPerMinute()),
            new BffPostgresReadiness(pg), new BffPostgresPaymentEventStore(pg), pg);
    }
}
