package com.jujin.agent.quant.selection;

import com.jujin.agent.quant.contract.StockScore;

import java.time.LocalDate;
import java.util.List;

/** 批量评分读取面；SelectionAbility 与板块/选股服务共用。 */
public interface ScoreSource {

    LocalDate latestDate();

    LocalDate latestDateOnOrBefore(LocalDate date);

    List<String> strategies();

    boolean knowsStrategy(String strategy);

    List<StockScore> query(LocalDate date, int topN, String strategy);
}
