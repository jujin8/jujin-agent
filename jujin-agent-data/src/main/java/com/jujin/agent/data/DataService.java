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
 * <p>默认实现 {@code DataServiceImpl} 整合 KlineStore + DataFeed + QuoteClient。
 */
public interface DataService {

    /** 解析股票身份（统一 code + market 表示）。 */
    StockIdentity resolveIdentity(String code, Market market);

    /** 获取股票名称。 */
    String getStockName(StockIdentity stock);

    /** 获取股票元信息（板块、行业、概念标签）。 */
    StockInfo getStockInfo(StockIdentity stock);

    /**
     * 只取稳定参考数据（交易所/板块/地区），不含行业与概念 — 回测/历史诊断用，
     * 避免把"今天"的分类快照注入历史日期（前视偏差）。见实现类 javadoc。
     */
    StockInfo getStockInfoStable(StockIdentity stock);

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
