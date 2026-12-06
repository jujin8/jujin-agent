package com.jujin.agent.market.model;

/** 标的类型。首版实际使用 SPOT/FUTURE/CONTINUOUS/FORWARD/INDEX/ETF。 */
public enum InstrumentKind {
    SPOT,
    FUTURE,
    CONTINUOUS,
    FORWARD,
    INDEX,
    ETF,
    OPTION,
    SPREAD,
    PERP
}
