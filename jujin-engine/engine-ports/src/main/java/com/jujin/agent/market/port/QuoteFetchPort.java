package com.jujin.agent.market.port;

import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.storage.Market;

import java.util.List;
import java.util.Map;

/** provider 特有的报价直取能力（不并入 LatestQuotePort）。 */
public interface QuoteFetchPort {

    Map<String, GlobalQuote> fetch(List<String> codes, Market market)
        throws java.io.IOException, InterruptedException;

    Map<String, GlobalQuote> fetchBySymbols(List<String> symbols);

    List<String[]> fetchDailyVolumes(String code, Market market, int days);
}
