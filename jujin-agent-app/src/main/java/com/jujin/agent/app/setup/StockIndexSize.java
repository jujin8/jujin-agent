package com.jujin.agent.app.setup;

/** 股票列表规模 —— 首启用来区分“索引还没加载”和“搜索无结果”。 */
@FunctionalInterface
public interface StockIndexSize {
    int size();
}
