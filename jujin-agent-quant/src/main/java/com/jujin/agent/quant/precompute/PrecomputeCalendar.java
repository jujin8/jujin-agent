package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 预计算用的交易日枚举 —— 与图形交易日历同源，只是把区间展开成列表。 */
final class PrecomputeCalendar {

    private PrecomputeCalendar() {}

    static List<LocalDate> tradingDays(LocalDate from, LocalDate to) {
        var days = new ArrayList<LocalDate>();
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) {
                days.add(d);
            }
            d = d.plusDays(1);
        }
        return days;
    }
}
