package com.jujin.bff.model;

import java.math.BigDecimal;

/** 钱包扣款余额不足；file/PostgreSQL 实现共用。 */
public final class BffInsufficientFundsException extends RuntimeException {
    final BigDecimal balance;

    public BffInsufficientFundsException(BigDecimal balance) {
        super("余额不足：当前 " + balance);
        this.balance = balance;
    }
}
