package com.jujin.agent.market.port;

import com.jujin.agent.market.model.MacroPoint;

import java.time.LocalDate;
import java.util.List;

/** 宏观/经济序列读取端口。 */
public interface MacroSeriesPort {

    List<MacroPoint> series(String seriesId, LocalDate from, LocalDate to);
}
