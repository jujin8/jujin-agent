package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.StockScore;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** Null-object fallback for tests/wiring that only exercise non-persistence behavior. */
final class NoopBatchScoreRepository implements BatchScoreRepository {
    @Override public List<StockScore> read(LocalDate date) { return List.of(); }
    @Override public void write(LocalDate date, List<StockScore> scores) { }
    @Override public int count(LocalDate date) { return 0; }
    @Override public Optional<LocalDate> latestDateOnOrBefore(LocalDate date) { return Optional.empty(); }
}
