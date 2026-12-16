package com.jujin.bff.port;

import com.jujin.bff.model.BffTopup;

import java.io.IOException;
import java.math.BigDecimal;

/**
 * 充值入账的原子状态 + 钱包资金操作。
 *
 * <p>PENDING → PAID 与钱包 credit/流水必须同一事务：否则并发 FAILED 回调或崩溃会留下
 * “钱包已加钱但订单 FAILED / 未 PAID”，或反向重复入账。
 */
public interface BffAtomicTopupStore {

    /**
     * PENDING → PAID 并在同一事务内给钱包入账（reference={@code topup:<id>} 幂等）。
     *
     * <p>非 PENDING 直接返回当前订单且不动钱包；钱包流水已存在时只推进状态不重复加钱。
     */
    BffTopup markPaidAndCredit(String id, String providerRef, BigDecimal expectedAmount)
            throws IOException;
}
