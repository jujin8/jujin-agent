package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

    /** 结构化两融记录 — 金额单位亿元，ratioPct 为百分比原值。 */
public record MarginRecord(LocalDate date, BigDecimal financeBal, BigDecimal financeBuy,
                               BigDecimal financeNetBuy, BigDecimal financeNetBuy3D,
                               BigDecimal financeNetBuy5D, BigDecimal financeNetBuy10D,
                               BigDecimal ratioPct, BigDecimal secBal,
                               String name, BigDecimal financeRepay,
                               BigDecimal secQty, BigDecimal secSell) {

    /** 兼容旧写入方：只关心核心 9 个字段。 */
    public MarginRecord(LocalDate date, BigDecimal financeBal, BigDecimal financeBuy,
                        BigDecimal financeNetBuy, BigDecimal financeNetBuy3D,
                        BigDecimal financeNetBuy5D, BigDecimal financeNetBuy10D,
                        BigDecimal ratioPct, BigDecimal secBal) {
        this(date, financeBal, financeBuy, financeNetBuy, financeNetBuy3D,
            financeNetBuy5D, financeNetBuy10D, ratioPct, secBal, null, null, null, null);
    }
}
