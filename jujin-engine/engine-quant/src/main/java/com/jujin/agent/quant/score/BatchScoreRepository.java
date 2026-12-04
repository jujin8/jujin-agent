package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.StockScore;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 批量评分结果的存储端口。
 *
 * <p>local 用文件，cloud 用共享对象存储。评分算法与结果查询逻辑留在
 * {@link BatchScoringService}；这里只回答「某天的评分是什么」以及最新日期。
 */
public interface BatchScoreRepository {

    List<StockScore> read(LocalDate date) throws IOException;

    void write(LocalDate date, List<StockScore> scores) throws IOException;

    int count(LocalDate date) throws IOException;

    Optional<LocalDate> latestDateOnOrBefore(LocalDate date) throws IOException;
}
