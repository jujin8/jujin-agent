package com.jujin.agent.market.model;

/**
 * 交易/报价场所。
 *
 * <p>{@link #US} 是首版美股聚合场所：旧 StockIdentity 没有交易所字段，
 * 精确交易所放在 Instrument.attributes.exchange。
 */
public enum Venue {
    // 股票
    SSE, SZSE, BSE, HKEX, NASDAQ, NYSE, US,

    // 中国期货
    SHFE, DCE, CZCE, INE, CFFEX,

    // 海外期货/贵金属
    LME, COMEX, NYMEX, LBMA,

    // 场外/聚合
    OTC
}
