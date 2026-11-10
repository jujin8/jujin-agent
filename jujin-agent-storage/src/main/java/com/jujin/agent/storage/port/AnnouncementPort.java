package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Optional;

/** 公司公告的新鲜度查询（体检用：公告缺失会让事件类分析失真）。 */
public interface AnnouncementPort {

    /** 该股最近一条公告的日期。 */
    Optional<LocalDate> latestDate(String code);
}
