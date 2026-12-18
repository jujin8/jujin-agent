package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.market.model.IndexCatalog;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import com.jujin.agent.storage.MarketTime;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloud 最新行情：用 active PostgreSQL 日线提供最近收盘快照。
 *
 * <p>Cloud 没有本地行情客户端；quote 的语义是“最近一个交易日的收盘行情”，
 * 不是盘中实时价。盘中实时报价由后续的行情采集链路提供，本实现不伪装实时。
 */
public final class CloudLatestQuote implements LatestQuotePort {

    private final KlineReadPort klines;
    private final StockCatalogPort catalog;
    private final ValuationPort valuations;

    /** 测试/只读场景：不补估值。 */
    public CloudLatestQuote(KlineReadPort klines, StockCatalogPort catalog) {
        this(klines, catalog, null);
    }

    @Inject
    public CloudLatestQuote(KlineReadPort klines, StockCatalogPort catalog,
                            ValuationPort valuations) {
        this.klines = klines;
        this.catalog = catalog;
        this.valuations = valuations;
    }

    @Override
    public GlobalQuote latest(StockIdentity stock) {
        var bars = recentBars(stock);
        if (bars.isEmpty()) return null;
        var last = bars.getLast();
        var prev = bars.size() > 1 ? bars.get(bars.size() - 2) : null;
        var lastClose = prev != null ? prev.close() : last.close();
        var changePct = lastClose == null || lastClose.signum() == 0
            ? null
            : last.close().subtract(lastClose)
                .multiply(BigDecimal.valueOf(100))
                .divide(lastClose, 4, RoundingMode.HALF_UP);
        var info = catalog.getCore(stock);
        var name = info != null ? info.name() : stock.name();
        // 指数 bars 的 amt 是“成交量×价格”推出来的，不能当成交额展示。
        boolean index = IndexCatalog.isCnBenchmark(stock.code());
        var builder = GlobalQuote.builder(StockIdentity.of(stock.code(), name, stock.market()))
            .curPrice(last.close())
            .lastClose(lastClose)
            .open(last.open())
            .high(last.high())
            .low(last.low())
            .volume(last.volume())
            .amount(index ? null : last.amount())
            .changePct(changePct)
            .timestamp(last.date().atTime(15, 0)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant())
            .source("cloud-eod");
        var valuation = valuation(stock, last.date());
        if (valuation != null) {
            builder.peTtm(valuation.peTtm()).pb(valuation.pbMrq());
            var totalYi = yi(valuation.totalMcap());
            if (totalYi != null) builder.marketCap(totalYi).totalValue(totalYi);
        }
        return builder.build();
    }

    @Override
    public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
        if (codes == null || codes.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, GlobalQuote>();
        for (String code : codes) {
            if (code == null || code.isBlank()) continue;
            try {
                var quote = latest(StockIdentity.of(code, market));
                if (quote != null) out.put(code, quote);
            } catch (RuntimeException ignored) {
                // 单只失败不影响批量：缺失的 code 不进入结果。
            }
        }
        return Map.copyOf(out);
    }

    private ValuationRecord valuation(StockIdentity stock, LocalDate asOf) {
        if (valuations == null) return null;
        try {
            var records = valuations.query(stock.code(), asOf);
            return records.isEmpty() ? null : records.getLast();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 估值表的 totalMcap 是元；GlobalQuote 的市值字段口径是亿元。 */
    private static BigDecimal yi(BigDecimal yuan) {
        if (yuan == null) return null;
        return yuan.divide(BigDecimal.valueOf(100_000_000), 2, RoundingMode.HALF_UP);
    }

    private List<KLineBar> recentBars(StockIdentity stock) {
        var to = MarketTime.today(stock.market());
        var from = to.minusDays(30);
        var bars = IndexCatalog.isCnBenchmark(stock.code())
            ? klines.queryIndex(stock.code(), stock.market(), KlinePeriod.DAILY, from, to)
            : klines.queryRaw(stock.code(), stock.market(), KlinePeriod.DAILY, from, to);
        return bars == null ? List.of() : bars;
    }
}
