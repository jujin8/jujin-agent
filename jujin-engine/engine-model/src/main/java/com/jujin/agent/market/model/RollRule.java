package com.jujin.agent.market.model;

/** 连续期货换月规则。 */
public enum RollRule {
    NONE,
    OPEN_INTEREST,
    VOLUME,
    FIXED_DAYS_BEFORE_EXPIRY,
    CALENDAR
}
