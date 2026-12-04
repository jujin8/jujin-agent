package com.jujin.agent.cloud;

import com.jujin.agent.storage.port.SectorPerfPort;

import java.time.LocalDate;
import java.util.Optional;

/** Cloud sector-performance boundary; backed by cloud snapshots when imported. */
public final class CloudSectorPerf implements SectorPerfPort {
    @Override public Optional<History> history(LocalDate endOrNull, int maxDays) {
        return Optional.empty();
    }
    @Override public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
        return Optional.empty();
    }
}
