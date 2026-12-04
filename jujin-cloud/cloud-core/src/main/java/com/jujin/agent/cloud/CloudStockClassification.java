package com.jujin.agent.cloud;

import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Cloud classification boundary until sector/industry classification is imported. */
public final class CloudStockClassification implements StockClassificationPort {
    @Override public boolean isEmpty() { return true; }
    @Override public int size() { return 0; }
    @Override public List<Sector> sectors(Kind kind) { return List.of(); }
    @Override public List<Sector> search(Kind kind, String query, int limit) { return List.of(); }
    @Override public List<Member> match(Kind kind, String query) { return List.of(); }
    @Override public Set<String> codes(Kind kind, String query) { return Set.of(); }
    @Override public Optional<Member> of(String code) { return Optional.empty(); }
}
