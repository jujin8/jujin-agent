package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;

/**
 * 虚拟组合的一笔成交。
 *
 * <p>{@code decision} 是触发这笔交易的评级（手工记账时为 BUY/SELL）；
 * {@code positionPct} 是当时传入的仓位百分比，仅作审计，不参与后续计算。
 */
public record Trade(String date, String code, String name, TradeDecision decision,
                    int positionPct, BigDecimal price, int shares,
                    BigDecimal fee, String reason) {}
