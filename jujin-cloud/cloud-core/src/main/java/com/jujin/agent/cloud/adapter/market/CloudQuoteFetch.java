package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.port.QuoteFetchPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import com.jujin.agent.storage.MarketTime;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cloud 报价直取：个股走 {@link LatestQuotePort}，指数走 active index bars。
 *
 * <p>指数必须按 {@code sh000001} 这类带前缀的符号取；云上没有腾讯报价客户端，
 * 因此指数用 PG 的 index 日线合成收盘报价，且不填成交额 —— index bars 的 amt
 * 是“成交量×价格”推出来的，展示成成交额会失真。
 */
public final class CloudQuoteFetch implements QuoteFetchPort {

    private static final Map<String, String> INDEX_NAMES = Map.of(
        "000001", "上证指数",
        "399001", "深证成指",
        "399006", "创业板指",
        "000016", "上证50",
        "000300", "沪深300",
        "000905", "中证500",
        "000906", "中证800");

    private final LatestQuotePort latest;
    private final KlineReadPort klines;
    private final StockCatalogPort catalog;

    @Inject
    public CloudQuoteFetch(LatestQuotePort latest, KlineReadPort klines,
                           StockCatalogPort catalog) {
        this.latest = latest;
        this.klines = klines;
        this.catalog = catalog;
    }

    @Override
    public Map<String, GlobalQuote> fetch(List<String> codes, Market market) {
        try {
            return latest.latestBatch(codes, market == null ? Market.CN : market);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    @Override
    public Map<String, GlobalQuote> fetchBySymbols(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, GlobalQuote>();
        for (String symbol : symbols) {
            String code = codeOf(symbol);
            if (code == null) continue;
            try {
                var quote = indexQuote(code);
                if (quote != null) out.put(code, quote);
            } catch (RuntimeException ignored) {
                // 单个指数失败不影响其它指数。
            }
        }
        return Map.copyOf(out);
    }

    @Override
    public List<String[]> fetchDailyVolumes(String code, Market market, int days) {
        if (code == null || code.isBlank() || days <= 0) return List.of();
        try {
            var m = market == null ? Market.CN : market;
            var to = MarketTime.today(m);
            var from = to.minusDays(Math.max(days + 3, 8) * 2L);
            var bars = klines.queryRaw(code, m,
                KlinePeriod.DAILY, from, to);
            if (bars == null || bars.isEmpty()) return List.of();
            int start = Math.max(0, bars.size() - days);
            var out = new ArrayList<String[]>(bars.size() - start);
            for (int i = start; i < bars.size(); i++) {
                var bar = bars.get(i);
                out.add(new String[]{bar.date().toString(), Long.toString(bar.volume())});
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private GlobalQuote indexQuote(String code) {
        var to = MarketTime.today();
        var bars = klines.queryIndex(code, Market.CN, KlinePeriod.DAILY,
            to.minusDays(30), to);
        if (bars == null || bars.isEmpty()) return null;
        var last = bars.getLast();
        var prev = bars.size() > 1 ? bars.get(bars.size() - 2) : null;
        var lastClose = prev != null ? prev.close() : last.close();
        var name = INDEX_NAMES.getOrDefault(code,
            catalog.getIdentity(code) != null ? catalog.getIdentity(code).name() : code);
        var builder = GlobalQuote.builder(StockIdentity.of(code, name, Market.CN))
            .curPrice(last.close())
            .lastClose(lastClose)
            .open(last.open())
            .high(last.high())
            .low(last.low())
            .volume(last.volume())
            .changePct(changePct(last.close(), lastClose))
            .timestamp(last.date().atTime(15, 0)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant())
            .source("cloud-eod-index");
        return builder.build();
    }

    private static BigDecimal changePct(BigDecimal price, BigDecimal prev) {
        if (price == null || prev == null || prev.signum() == 0) return null;
        return price.subtract(prev).multiply(BigDecimal.valueOf(100))
            .divide(prev, 4, RoundingMode.HALF_UP);
    }

    private static String codeOf(String symbol) {
        if (symbol == null) return null;
        var s = symbol.strip().toLowerCase(Locale.ROOT);
        if (s.length() > 2 && (s.startsWith("sh") || s.startsWith("sz") || s.startsWith("bj"))) {
            s = s.substring(2);
        }
        return s.isBlank() ? null : s;
    }
}
