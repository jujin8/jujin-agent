package com.jujin.agent.storage.model;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 统一的行情标准 bar —— 所有写库路径只接受这一种形态。
 *
 * <h2>口径（全仓唯一）</h2>
 * <ul>
 *   <li><b>价格</b>：不复权真实价（RAW）。前复权只在读取时按 {@code AdjFactorStore} 计算。</li>
 *   <li><b>成交量</b>：手（1 手 = 100 股）。</li>
 *   <li><b>成交额</b>：万元。</li>
 *   <li><b>币种</b>：CN 为 CNY（本版 K 线写库只承诺 CN）。</li>
 * </ul>
 *
 * <p>实现 {@link KLineBar} 以便直接交给 {@code KlineStore.upsert}；但**不要在适配器里直接调用
 * KlineStore** —— 唯一写库入口是 {@code MarketBarIngestor}（它负责按源声明归一化与拒绝非法数据）。
 */
public record CanonicalBar(
    String code,
    Market market,
    KlinePeriod period,
    LocalDate tradeDate,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    BigDecimal close,
    long volumeLots,
    BigDecimal amountWan,
    String currency,
    String source,
    Instant fetchedAt,
    LocalDate dataAsOf) implements KLineBar {

    @Override public LocalDate date() { return tradeDate; }
    @Override public long volume() { return volumeLots; }
    @Override public BigDecimal amount() { return amountWan; }
}
