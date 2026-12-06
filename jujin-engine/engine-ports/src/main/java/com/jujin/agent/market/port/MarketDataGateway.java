package com.jujin.agent.market.port;

import com.jujin.agent.market.model.GlobalQuote;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.storage.StockInfo;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;

import java.util.List;

/**
 * **结构化**行情读取门面 —— 分析管线取"对象"（K 线 / 报价 / 证券身份）的入口。
 *
 * <p>每个方法遵循 read-through：本地查 → 判新鲜度 → 必要时采集 → 落库 → 返回。
 * 默认实现 {@code MarketDataGatewayImpl} 整合 KlineStore + MarketDataFeed + QuoteClient。
 *
 * <h2>命名：它为什么叫 Gateway 而不是 Service/Store</h2>
 * 数据层有四个层次，名字必须能一眼分开它们：
 * <ul>
 *   <li>{@link com.jujin.agent.market.spi.SourceAdapter} — **一个上游**（腾讯/新浪/本地库），
 *       抓回来的是拼好的文本 {@code DataItem}</li>
 *   <li>{@link com.jujin.agent.market.source.MarketDataFeed} — 多源扇出、故障转移、健康度</li>
 *   <li>{@link com.jujin.agent.market.store.TopicDataResolver} — **按主题解析**
 *       （会话缓存 → 持久缓存 → 实时），返回文本</li>
 *   <li>本接口 — **结构化**读取：返回 {@code KLineBar}/{@code GlobalQuote}/{@code StockInfo}
 *       这类对象，供计算与展示直接消费</li>
 * </ul>
 * 叫 "Service" 会与项目里几十个 {@code *Service}（调度/组合/回测/画像…）混在一起，
 * 看名字不知道它读数据；叫 "Store" 又与 {@code KlineStore} 这类真正的表读写冲突。
 * "Gateway" 的准确含义是：**跨进数据层的唯一门**，门后是几种存储与几种上游。
 *
 * <p><b>它不是消费者侧的窄端口。</b>纯历史计算应注入 {@code KlineReadPort}，
 * 最新报价应注入 {@code LatestQuotePort}；本接口只负责 read-through、新鲜度判断、
 * 上游 fallback 和必要的持久化编排。
 */
public interface MarketDataGateway {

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
