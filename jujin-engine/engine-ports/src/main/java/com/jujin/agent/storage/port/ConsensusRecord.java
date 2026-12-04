package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

    /** 一条一致预期记录（每股口径）。 */
public record ConsensusRecord(String fiscalYear, int analystCount,
                                  Double eps, Double pe, Double peg) {}
