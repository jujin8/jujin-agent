package com.jujin.bff;

import java.math.BigDecimal;

/** 钱包扣款余额不足；file/PostgreSQL 实现共用。 */
final class BffInsufficientFundsException extends RuntimeException {
    final BigDecimal balance;

    BffInsufficientFundsException(BigDecimal balance) {
        super("余额不足：当前 " + balance);
        this.balance = balance;
    }
}
