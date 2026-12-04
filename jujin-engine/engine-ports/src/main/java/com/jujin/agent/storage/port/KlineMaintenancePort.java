package com.jujin.agent.storage.port;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;

import java.time.LocalDate;
import java.util.List;

/**
 * 行情数据的**体检动作** —— 断点检测与指数行集覆盖。
 *
 * <p>为什么不放进 {@link KlineReadPort}：那个端口服务的是"取一段 K 线去算"的人
 * （回测、评分、诊股），语义是取数；这里问的是"这段数据有没有洞、它挂在哪个行集"，
 * 是**运维问题**。把两者混在一个接口里，会让每个只想取数的调用方也拿到运维能力。
 *
 * <p>当前消费者只有管理端点（`/api/data/stats`）。它此前直接注入 `KlineStore`，
 * 于是 HTTP 层同时握着"读数据"和"查数据健康"两件事。
 */
public interface KlineMaintenancePort {

    /** 某标的某周期的日期断点（缺失的交易日）。 */
    List<LocalDate> detectGaps(String code, Market market, KlinePeriod period, int toleranceDays);

    /** 某标的的**指数行集**条数（与普通行集分开计，用于判断"它是不是指数"）。 */
    long countIndex(String code, Market market, KlinePeriod period);
}
