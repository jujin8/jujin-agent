package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Optional;

/** 板块快照的新鲜度查询（体检用）。 */
public interface SectorPort {

    /** 某个来源/板块类型的最新快照日期。 */
    Optional<LocalDate> latestDate(String source, String type);
}
