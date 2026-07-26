package com.jujin.agent.data;

import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;

import java.util.List;

/**
 * 统一数据服务接口 — 消费端的唯一数据入口。
 *
 * <p>每个方法遵循 read-through cache 模式：
 * 本地查找 → 判断新鲜度 → 必要时从外部采集 → 持久化 → 返回。
 *
 * <p>默认实现 {@link DataServiceImpl} 整合 KlineStore + DataFeed + QuoteClient。
 */
public interface DataService {

    /** 解析股票身份（统一 code + market 表示）。 */
    StockIdentity resolveIdentity(String code, Market market);

    /** 获取股票名称。 */
    String getStockName(StockIdentity stock);

    /** 获取股票元信息（板块、行业、概念标签）。 */
    StockInfo getStockInfo(StockIdentity stock);

    /** 补全股票元信息（含 Fuyao 数据）。 */
    StockInfo enrichStockInfo(StockIdentity stock);

    /** 获取日线 K 线。 */
    List<? extends KLineBar> getKLine(StockIdentity stock);

    /** 获取指定周期的 K 线（"DAILY" / "WEEKLY" / "MONTHLY"）。 */
    List<? extends KLineBar> getKLine(StockIdentity stock, String period);

    /** 获取实时行情。 */
    GlobalQuote getQuote(StockIdentity stock);

    /** 按主题获取数据（news/fundamentals/fundflow 等）。 */
    DataItem getData(DataTopic topic, StockIdentity stock);
}
