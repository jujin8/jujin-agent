package com.jujin.agent.quant.portfolio;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local default repository for tests/embedded hosts without durable storage. */
public final class InMemoryPortfolioRepository implements PortfolioRepository {

    private final Map<String, PortfolioSnapshot> byAccount = new ConcurrentHashMap<>();

    @Override public PortfolioSnapshot load(String accountId) {
        return byAccount.getOrDefault(accountId,
            new PortfolioSnapshot(PortfolioCodec.INITIAL_CASH, java.util.List.of(), java.util.List.of()));
    }

    @Override public void save(String accountId, PortfolioSnapshot snapshot) {
        byAccount.put(accountId, snapshot);
    }
}
