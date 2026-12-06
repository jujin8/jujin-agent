package com.jujin.agent.market.model;

/** 资产类别。与交易场所解耦，避免把资产语义塞进 Market。 */
public enum AssetClass {
    EQUITY,
    FUTURE,
    FX,
    METAL,
    RATES,
    INDEX,
    CRYPTO
}
