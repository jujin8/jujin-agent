package com.jujin.agent.market.derive;

import java.time.LocalDate;

/** 从每日全市场快照派生板块快照的窄端口。 */
@FunctionalInterface
public interface SectorDerivePort {

    /** 派生 [from, to] 的行业/概念板块快照；返回写入条目数。 */
    int derive(LocalDate from, LocalDate to);
}
