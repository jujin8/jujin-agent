package com.jujin.agent.storage.port;

import com.jujin.agent.storage.MarketTime;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 融资融券序列读取端口（余额/买入/净买入 1/3/5/10 日/占比/融券余量）。 */
public interface MarginPort {

    /** 截至 asOf 的两融序列（日期升序）。 */
    List<MarginRecord> query(String code, LocalDate asOf);

    default Optional<LocalDate> latestDate(String code) {
        return query(code, MarketTime.today()).stream()
            .map(MarginRecord::date).max(java.util.Comparator.naturalOrder());
    }

    /** LLM 摘要文本；只有支持文本 payload 的存储实现才有值。 */
    default List<String> queryText(String code, LocalDate asOf) {
        return List.of();
    }
}
