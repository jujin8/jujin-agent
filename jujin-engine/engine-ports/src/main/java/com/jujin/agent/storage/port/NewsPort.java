package com.jujin.agent.storage.port;


import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.model.NewsArticle;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 新闻读写的端口 —— 供"回放要补数、体检要看新鲜度"的场景用。
 *
 * <p>为什么含写：历史重放（{@code DiagnosisReplayService}）在补某天的新闻，
 * 那是这个端口唯一的写入方，且和读共用同一个键（code + 日期）。
 */
public interface NewsPort {

    /** 写入某次采集得到的新闻。 */
    void append(String code, List<NewsArticle> articles, LocalDate fetchDate);

    /** 该股最近一条新闻的日期。 */
    Optional<LocalDate> latestDate(String code);

    default Optional<LocalDate> earliestDate(String code) { return Optional.empty(); }

    /** 该股全部新闻行（日期升序）；供事件时间线/事件研究一次加载。 */
    List<DatedLine> queryAll(String code);
}
