package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

    /** 结构化两融记录 — 金额单位亿元，ratioPct 为百分比原值。 */
public record MarginRecord(LocalDate date, BigDecimal financeBal, BigDecimal financeBuy,
                               BigDecimal financeNetBuy, BigDecimal financeNetBuy3D,
                               BigDecimal financeNetBuy5D, BigDecimal financeNetBuy10D,
                               BigDecimal ratioPct, BigDecimal secBal) {}
