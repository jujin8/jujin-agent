package com.jujin.bff;

import java.io.IOException;
import java.nio.file.Path;

/** 选择文件或 PostgreSQL 存储；两者实现同一组端口。 */
final class BffStorageFactory {

    record Stores(BffWalletStorePort wallets, BffBillStorePort bills,
                  BffTopupStorePort topups, AutoCloseable closeable) {}

    private BffStorageFactory() {}

    static Stores create(BffApplication.Config config, Path topupPath) throws IOException {
        if ("postgres".equalsIgnoreCase(config.storageMode())) {
            var pg = new BffPg(config.dbUrl(), config.dbUser(), config.dbPassword());
            pg.initSchema();
            return new Stores(new PostgresBffWalletStore(pg), new PostgresBffBillStore(pg),
                new PostgresBffTopupStore(pg), pg);
        }
        var wallets = new BffWalletStore(config.walletStorePath());
        var bills = new BffBillStore(config.billStorePath());
        var topups = new BffTopupStore(topupPath);
        return new Stores(wallets, bills, topups, null);
    }
}
