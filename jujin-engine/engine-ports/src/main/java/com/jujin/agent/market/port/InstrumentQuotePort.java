package com.jujin.agent.market.port;

import com.jujin.agent.market.model.InstrumentId;
import com.jujin.agent.market.model.InstrumentQuote;

import java.util.List;
import java.util.Map;

/** 通用多资产最新报价。 */
public interface InstrumentQuotePort {

    InstrumentQuote latest(InstrumentId id);

    Map<InstrumentId, InstrumentQuote> latestBatch(List<InstrumentId> ids);
}
