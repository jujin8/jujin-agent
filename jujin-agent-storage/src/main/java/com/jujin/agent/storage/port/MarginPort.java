package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;

/** 融资融券序列读取端口（余额/买入/净买入 1/3/5/10 日/占比/融券余量）。 */
public interface MarginPort {

    /** 截至 asOf 的两融序列（日期升序）。 */
    List<MarginRecord> query(String code, LocalDate asOf);
}
