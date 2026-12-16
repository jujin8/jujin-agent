package com.jujin.agent.cloud.adapter.market;


import java.time.LocalDate;

/** 行情刷新后的派生数据重建入口；便于测试替换。 */
public interface CloudDerivedDataRefresherPort {
    void schedule(LocalDate from, LocalDate to);

    void runNow();
}
