package com.jujin.agent.account.service;

import com.jujin.agent.storage.Market;

import java.util.Set;

/** 各市场默认自选；local/cloud adapter 共用。 */
public final class WatchlistDefaults {

    private WatchlistDefaults() {}

    public static Set<String> defaultWatchlist(Market market) {
        return switch (market) {
            case US -> Set.of("AAPL","TSLA","MSFT","GOOGL","NVDA","META","AMZN","BABA","NIO","JD");
            case HK -> Set.of("00700","09988","00388","00941","01810","02318","09618","02015","09888","09626");
            default -> Set.of("600519","000858","688017","601318","600036","000333","002475","300750","603259","600809");
        };
    }
}
