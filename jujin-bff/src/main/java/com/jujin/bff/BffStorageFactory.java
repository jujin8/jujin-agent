package com.jujin.bff;

import java.io.IOException;

/** 选择文件或 PostgreSQL 存储；两者实现同一组端口。 */
final class BffStorageFactory {

    record Stores(BffUserStorePort users, BffWalletStorePort wallets,
                  BffBillStorePort bills, BffTopupStorePort topups,
                  BffRefreshTokenStorePort refresh, AutoCloseable closeable) {}

    private BffStorageFactory() {}

    static Stores create(BffApplication.Config config) throws IOException {
        var pg = new BffPg(config.dbUrl(), config.dbUser(), config.dbPassword());
        pg.migrate();
        return new Stores(new PostgresBffUserStore(pg),
            new PostgresBffWalletStore(pg), new PostgresBffBillStore(pg),
            new PostgresBffTopupStore(pg),
            new PostgresBffRefreshTokenStore(pg, config.refreshTokenTtlSeconds()), pg);
    }
}
