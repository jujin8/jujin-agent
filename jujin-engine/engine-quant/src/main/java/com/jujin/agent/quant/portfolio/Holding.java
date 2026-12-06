package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;

/** 一笔持仓 lot：同一代码多次买入会保留多行，卖出按 FIFO 扣减。 */
public record Holding(String code, String name, int shares, BigDecimal costBasis) {}
