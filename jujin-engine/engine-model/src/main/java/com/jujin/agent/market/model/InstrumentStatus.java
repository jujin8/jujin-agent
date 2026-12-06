package com.jujin.agent.market.model;

/** 标的生命周期状态。到期/退市不等于删除历史数据。 */
public enum InstrumentStatus {
    ACTIVE,
    EXPIRED,
    DELISTED,
    PENDING
}
