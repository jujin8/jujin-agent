package com.jujin.agent.storage.port;

import com.jujin.agent.storage.DatedLine;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 个股资金流文本缓存读取端口（上游格式化文本，按日期升序）。 */
public interface FundFlowPort {

    /** 该股全部资金流行（日期升序）；没有数据返回空列表。 */
    List<DatedLine> queryAll(String code);

    default Optional<LocalDate> latestDate(String code) {
        return queryAll(code).stream().map(DatedLine::date)
            .max(java.util.Comparator.naturalOrder());
    }
}
