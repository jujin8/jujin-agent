package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.NewsArticle;

import java.time.LocalDate;
import java.util.List;

/** 新闻采集写入端口。 */
public interface NewsWritePort {
    void append(String code, List<NewsArticle> articles, LocalDate fetchDate);
}
