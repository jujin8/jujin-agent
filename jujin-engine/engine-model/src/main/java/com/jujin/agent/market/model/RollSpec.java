package com.jujin.agent.market.model;

import java.util.Objects;

/** 连续合约换月参数。规则属于 BarSpec，不进入 InstrumentId。 */
public record RollSpec(
    RollRule rule,
    int daysBeforeExpiry,
    int minDaysBetweenRolls,
    String calendarId
) {

    public static RollSpec none() {
        return new RollSpec(RollRule.NONE, 0, 0, null);
    }

    public RollSpec {
        rule = rule == null ? RollRule.NONE : rule;
        if (daysBeforeExpiry < 0 || minDaysBetweenRolls < 0) {
            throw new IllegalArgumentException("roll 参数不能为负");
        }
        calendarId = calendarId == null || calendarId.isBlank() ? null : calendarId.strip();
    }

    public String key() {
        return rule.name() + "/" + daysBeforeExpiry + "/" + minDaysBetweenRolls
            + "/" + (calendarId == null ? "-" : calendarId);
    }
}
