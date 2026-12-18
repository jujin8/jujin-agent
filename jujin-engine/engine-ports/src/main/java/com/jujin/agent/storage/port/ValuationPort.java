package com.jujin.agent.storage.port;

import com.jujin.agent.storage.MarketTime;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 估值序列读取端口（PE/PB/PS/PCF/市值）。
 *
 * <p>消费方是因子引擎的估值类因子与分位计算 —— 它们只关心"某股截至某日有哪些估值点"，
 * 不关心这些点存在哪张表、用什么格式序列化。
 */
public interface ValuationPort {

    /** 截至 asOf 的估值序列（日期升序）。 */
    List<ValuationRecord> query(String code, LocalDate asOf);

    default Optional<LocalDate> latestDate(String code) {
        return query(code, MarketTime.today()).stream()
            .map(ValuationRecord::date).max(java.util.Comparator.naturalOrder());
    }
}
