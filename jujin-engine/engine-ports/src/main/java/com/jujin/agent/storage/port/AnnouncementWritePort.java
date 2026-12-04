package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.Announcement;

import java.time.LocalDate;
import java.util.List;

/** 公告采集写入端口。 */
public interface AnnouncementWritePort {
    void append(String code, List<Announcement> announcements, LocalDate fetchDate);
}
