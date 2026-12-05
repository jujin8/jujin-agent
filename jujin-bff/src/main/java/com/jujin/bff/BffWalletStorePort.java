package com.jujin.bff;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

/** 钱包存储端口；文件实现单实例，PostgreSQL 实现支持多副本事务。 */
interface BffWalletStorePort {
    BffWallet wallet(String accountId);

    BffWalletTransaction credit(String accountId, BigDecimal amount, String reference)
            throws IOException;

    BffWalletTransaction debit(String accountId, BigDecimal amount, String reference)
            throws IOException;

    List<BffWalletTransaction> transactions(String accountId, int limit);
}
