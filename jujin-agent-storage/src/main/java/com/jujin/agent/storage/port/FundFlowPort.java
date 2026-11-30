package com.jujin.agent.storage.port;

import com.jujin.agent.storage.DatedLine;

import java.util.List;

/** 个股资金流文本缓存读取端口（上游格式化文本，按日期升序）。 */
public interface FundFlowPort {

    /** 该股全部资金流行（日期升序）；没有数据返回空列表。 */
    List<DatedLine> queryAll(String code);
}
