package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.storage.Market;

import com.jujin.agent.local.market.client.KLineAmountSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * K 线成交额字段级合并器（方案 A 组合口径）。
 *
 * <p>K 线是一个数据结构，各字段从不同源组合：
 * <ul>
 *   <li>OHLCV — 腾讯日 K（可信度 9，不复权真实价，永不漂移）</li>
 *   <li>amount（成交额）— 东财 push2his（唯一真实成交额 CN 源）</li>
 *   <li>复权因子 — 东财分红记录推导（AdjFactorStore，方案 A）</li>
 * </ul>
 *
 * <p>{@link #enrich} 仅回填<b>近期窗口</b>（默认 120 天）的真实成交额——流动性过滤、
 * 近期因子计算只依赖近期 amount，控制东财调用成本（每只每次 1 个请求）。
 * 东财失败/无记录时保留原值（腾讯 volume×VWAP 估算），永不抛异常阻断 K 线链路。
 */
public final class KLineAmountEnricher {

    /** 回填窗口：仅近期 N 天补真实成交额。 */
    static final int AMOUNT_LOOKBACK_DAYS = 120;
    private static final Logger LOG = LoggerFactory.getLogger(KLineAmountEnricher.class);
    private final KLineAmountSource amountSource;

    public KLineAmountEnricher(KLineAmountSource amountSource) {
        this.amountSource = amountSource;
    }

    /**
     * 用东财真实成交额回填 bars 近期窗口的 amount；东财不可用/无该日记录时保留原 bar。
     *
     * @return 新的不可变列表（含真实 amount 的 {@link BarWithAmount} 包装），异常时原样返回。
     */
    public List<KLineBar> enrich(String code, Market market, List<? extends KLineBar> bars) {
        if (bars == null || bars.isEmpty() || amountSource == null) return List.copyOf(bars);
        LocalDate last = bars.get(bars.size() - 1).date();
        LocalDate start = last.minusDays(AMOUNT_LOOKBACK_DAYS);
        var amounts = fetchSafely(code, start, last.plusDays(1));
        if (amounts == null || amounts.isEmpty()) return List.copyOf(bars);

        var out = new ArrayList<KLineBar>(bars.size());
        for (var b : bars) {
            BigDecimal real = amounts.get(b.date());
            out.add(real != null ? new BarWithAmount(b, real) : b);
        }
        return List.copyOf(out);
    }

    private java.util.Map<LocalDate, BigDecimal> fetchSafely(String code, LocalDate start, LocalDate end) {
        try {
            return amountSource.fetchAmounts(code, start, end);
        } catch (Exception e) {
            LOG.debug("amount enrich failed for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /**
     * 委托 bar 但覆盖 amount 的不可变包装。空 amount 用 0 保持 KLineBar 约定。
     */
    public record BarWithAmount(KLineBar base, BigDecimal amount) implements KLineBar {
        @Override public LocalDate date() { return base.date(); }
        @Override public BigDecimal open() { return base.open(); }
        @Override public BigDecimal high() { return base.high(); }
        @Override public BigDecimal low() { return base.low(); }
        @Override public BigDecimal close() { return base.close(); }
        @Override public long volume() { return base.volume(); }
        @Override public BigDecimal amount() { return amount == null ? BigDecimal.ZERO : amount; }
    }
}
