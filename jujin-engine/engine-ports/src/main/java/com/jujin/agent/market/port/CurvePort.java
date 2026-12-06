package com.jujin.agent.market.port;

import com.jujin.agent.market.model.CurvePoint;
import com.jujin.agent.market.model.InstrumentId;

import java.time.LocalDate;
import java.util.List;

/** 期货/远期期限结构读取端口。 */
public interface CurvePort {

    List<CurvePoint> curve(InstrumentId underlying, LocalDate asOf);
}
