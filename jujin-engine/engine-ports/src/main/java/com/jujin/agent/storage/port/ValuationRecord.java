package com.jujin.agent.storage.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

    /** 一日估值记录。 */
public record ValuationRecord(LocalDate date, BigDecimal peTtm, BigDecimal pbMrq,
                                  BigDecimal psTtm, BigDecimal pcfOcfTtm,
                                  BigDecimal totalMcap) {}
