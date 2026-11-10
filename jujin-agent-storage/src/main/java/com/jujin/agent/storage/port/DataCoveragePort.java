package com.jujin.agent.storage.port;

import java.time.LocalDate;

/**
 * 公开库的**覆盖度** —— 回答"这份数据够不够用、新不新"，而不是"表叫什么、列长什么样"。
 *
 * <p>为什么不是表级端口：两个消费者问的是同一个产品问题（数据够不够下判断 / 数据变没变），
 * 但它们的 SQL 各写了一遍，各自散落在 abilities 与 app 里 —— 表名一改，编译器不报，
 * 只有运行期那条 `no such table` 的 WARN。端口按**用例**建，这个用例就是"取覆盖事实"。
 *
 * <p>数据集用**产品口径**命名（{@code QUOTE} / {@code FUNDAMENTAL} …），不是表名：
 * 当前它们一一对应，但将来一个数据集换表（比如行情拆冷热）时，消费者不该跟着改。
 */
public interface DataCoveragePort {

    /** 产品口径的数据集。 */
    enum Dataset {
        /** 行情：日线 bars（不含指数行集）。 */
        QUOTE,
        /** 财报：fin_data。 */
        FUNDAMENTAL,
        /** 预计算因子：precomputed_factors。 */
        FACTOR,
        /** 新闻/公告：news。 */
        EVENT,
        /** 估值快照：valuation。 */
        SNAPSHOT
    }

    /**
     * 一个数据集的覆盖事实。
     *
     * @param rows   行数（0 = 这个库还没采过）
     * @param codes  覆盖的标的数
     * @param latest 最新一期日期（{@code null} = 没有数据或日期不可解析）
     */
    record Coverage(Dataset dataset, long rows, long codes, LocalDate latest) {
        public boolean empty() { return rows == 0; }
    }

    /**
     * 取一个数据集的覆盖事实。
     *
     * <p><b>不抛异常</b>：库还没建好时返回"空覆盖"，与"确实没采"在调用方看来是同一种状态 ——
     * 那是刻意的，调用方据此决定"要不要刷数据"，而不是崩掉整个调度。
     */
    Coverage coverage(Dataset dataset);
}
