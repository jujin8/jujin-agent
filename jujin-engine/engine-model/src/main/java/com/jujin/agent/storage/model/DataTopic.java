package com.jujin.agent.storage.model;

/**
 * Stable query topics the diagnosis engine uses to request data from the MarketDataFeed.
 */
public enum DataTopic {
    QUOTE,         // Real-time price snapshot
    KLINE_DAILY,         // Daily OHLCV bars
    KLINE_WEEKLY,  // Weekly OHLCV bars
    KLINE_MONTHLY, // Monthly OHLCV bars
    NEWS,          // Financial news articles
    FINANCIALS,    // Financial statements + key metrics
    SENTIMENT,     // Social/community sentiment
    FUND_FLOW,     // Capital flow, northbound money
    SIGNALS,       // Dragon tiger, consensus, concept blocks
    INDUSTRY,      // Industry ranking, hot stocks
    POLICY,        // Regulatory announcements, corporate disclosures
    /** 打板数据: 涨停/炸板/跌停/昨涨停池 + 涨停原因题材 */
    LIMIT_UP,
    /** 热点强势股归因: 题材热度 + 归因标签 */
    HOT_STOCKS,
    /** 融资融券明细: 融资余额/买入/净买入(1/3/5/10日) + 融券余量 */
    MARGIN
}
