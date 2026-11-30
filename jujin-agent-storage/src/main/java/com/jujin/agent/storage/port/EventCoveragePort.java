package com.jujin.agent.storage.port;

import java.time.LocalDate;

/**
 * 事件表覆盖度 —— 只回答“本地有多少、覆盖哪些股票、日期范围”，不暴露表实现。
 *
 * <p>事件研究工具靠它判断“没采到”还是“确实没有事件”；表名由调用方在白名单内传入。
 */
public interface EventCoveragePort {

    /** 事件表名（实现方需做白名单校验）。 */
    Coverage coverage(String table);

    /** 一张事件表的覆盖事实。 */
    record Coverage(long rows, int codes, LocalDate minDate, LocalDate maxDate) {}
}
