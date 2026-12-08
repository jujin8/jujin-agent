package com.jujin.bff.port;

import com.jujin.bff.model.BffWallet;
import com.jujin.bff.model.BffWalletTransaction;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

/** 钱包存储端口；文件实现单实例，PostgreSQL 实现支持多副本事务。 */
public interface BffWalletStorePort {
    public BffWallet wallet(String accountId);

    public BffWalletTransaction credit(String accountId, BigDecimal amount, String reference)
            throws IOException;

    public BffWalletTransaction debit(String accountId, BigDecimal amount, String reference)
            throws IOException;

    public List<BffWalletTransaction> transactions(String accountId, int limit);
}
