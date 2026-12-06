package com.jujin.agent.cloud;

import java.time.LocalDate;

/** 从每日全市场快照派生板块快照的窄端口（便于调度与测试解耦）。 */
@FunctionalInterface
interface CloudSectorDerivePort {

    /** 派生 [from, to] 的行业/概念板块快照；返回写入条目数。 */
    int derive(LocalDate from, LocalDate to);
}
