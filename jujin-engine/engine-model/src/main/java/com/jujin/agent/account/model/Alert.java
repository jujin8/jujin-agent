package com.jujin.agent.account.model;

import java.math.BigDecimal;

/** 账户价格预警。 */
public record Alert(String code, String name, BigDecimal targetPrice,
                    String direction, boolean triggered) {}
