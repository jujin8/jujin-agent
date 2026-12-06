package com.jujin.agent.market.source;


import java.util.List;
import java.util.Set;

/** abilities 所需的数据刷新能力；采集实现仍在 local/cloud adapter。 */
public interface MarketDataRefreshPort {

    List<MarketDataFeed.SourceInfo> sources();

    int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters) throws Exception;

    int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters,
                   Set<String> onlyAdapters) throws Exception;

    Result refreshAll(SourceRouteProfile profile, Set<String> skipAdapters);

    Result refreshAll(SourceRouteProfile profile, Set<String> skipAdapters, Set<String> onlyAdapters);

    Result refreshAllIfStale(int maxAgeDays, SourceRouteProfile profile, Set<String> skipAdapters);

    Result refreshAllIfStale(int maxAgeDays, SourceRouteProfile profile,
                             Set<String> skipAdapters, Set<String> onlyAdapters);

    record Result(int bars, int succeeded, int failed, int skipped, int total) {}
}
