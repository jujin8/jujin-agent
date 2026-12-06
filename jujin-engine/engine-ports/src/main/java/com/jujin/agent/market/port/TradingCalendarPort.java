package com.jujin.agent.market.port;

import com.jujin.agent.market.model.TradingSession;

import java.time.LocalDate;
import java.util.List;

/** 按 calendarId 查询交易日与交易时段。 */
public interface TradingCalendarPort {

    boolean isTradingDay(String calendarId, LocalDate date);

    List<TradingSession> sessions(String calendarId, LocalDate date);
}
