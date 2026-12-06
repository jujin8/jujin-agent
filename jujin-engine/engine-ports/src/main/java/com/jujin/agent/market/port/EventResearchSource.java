package com.jujin.agent.market.port;

import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.port.AnnouncementPort;

import java.time.LocalDate;
import java.util.List;

/** 事件研究所需的公告/新闻读取面，不包含采集进度与后台任务控制。 */
public interface EventResearchSource {

    List<AnnouncementPort.Item> announcements(String code, LocalDate since, LocalDate asOf);

    List<DatedLine> news(String code);
}
