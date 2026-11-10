package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record Snapshot(LocalDate date, List<ConsensusRecord> records) {}
