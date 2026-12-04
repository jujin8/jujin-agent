package com.jujin.agent.cloud;

import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.market.service.DataRefreshPort;
import com.jujin.agent.market.service.RouteProfile;

import java.util.List;
import java.util.Set;

/** Cloud data-refresh boundary: no local collectors; refresh is a cloud ingestion job. */
public final class CloudDataRefresh implements DataRefreshPort {
    @Override public List<DataFeed.SourceInfo> sources() { return List.of(); }
    @Override public int refreshOne(String code, RouteProfile profile, Set<String> skipAdapters) { return 0; }
    @Override public int refreshOne(String code, RouteProfile profile, Set<String> skipAdapters,
                                    Set<String> onlyAdapters) { return 0; }
    @Override public Result refreshAll(RouteProfile profile, Set<String> skipAdapters) {
        return new Result(0, 0, 0, 0, 0);
    }
    @Override public Result refreshAll(RouteProfile profile, Set<String> skipAdapters,
                                       Set<String> onlyAdapters) {
        return new Result(0, 0, 0, 0, 0);
    }
    @Override public Result refreshAllIfStale(int maxAgeDays, RouteProfile profile,
                                              Set<String> skipAdapters) {
        return new Result(0, 0, 0, 0, 0);
    }
    @Override public Result refreshAllIfStale(int maxAgeDays, RouteProfile profile,
                                              Set<String> skipAdapters, Set<String> onlyAdapters) {
        return new Result(0, 0, 0, 0, 0);
    }
}
