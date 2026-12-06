package com.jujin.agent.market.port;

import com.jujin.agent.market.model.Bar;
import com.jujin.agent.market.model.BarSpec;
import com.jujin.agent.market.model.InstrumentId;

import java.time.Instant;
import java.util.List;

/** 通用多资产价格序列；BarSpec 显式表达周期、复权和换月口径。 */
public interface PriceSeriesPort {

    List<Bar> bars(InstrumentId id, BarSpec spec, Instant from, Instant to);
}
