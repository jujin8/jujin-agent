package com.jujin.agent.quant.contract;

import com.jujin.agent.storage.Market;
import com.jujin.agent.market.index.StockCatalogPort;

import java.time.LocalDate;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;

/**
 * A 股默认选股过滤器实现。
 * 规则与旧版 {@code UniverseFilter} 静态方法完全一致，回归保护。
 */
final class DefaultFilter implements UniverseFilter {

    static final UniverseFilter INSTANCE = new DefaultFilter();

    private static final int MIN_TRADING_DAYS = 60;
    private static final String[] ST_PREFIXES = {"ST", "*ST", "SST", "S*ST", "NST"};

    private DefaultFilter() {}

    @Override
    public boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        String u = name.toUpperCase().strip();
        return u.startsWith("*ST") || u.startsWith("ST")
            || u.startsWith("SST") || u.startsWith("S*ST")
            || u.startsWith("NST") || u.contains("退");
    }

    @Override
    public boolean isTradeable(String code, String name, LocalDate asOf,
                                StockCatalogPort index, KlineReadPort store) {
        if (name == null || name.isBlank()) return false;
        String upper = name.toUpperCase();
        for (String p : ST_PREFIXES) {
            if (upper.startsWith(p)) return false;
        }
        int tradingDays = countTradingDays(code, asOf, store);
        return tradingDays >= MIN_TRADING_DAYS;
    }

    @Override
    public boolean isLiquid(String code, LocalDate asOf, KlineReadPort store) {
        try {
            var bars = store.query(code, Market.CN, KlinePeriod.DAILY,
                asOf.minusDays(40), asOf);
            if (bars == null || bars.size() < 20) return false;
            double sum = 0; int n = 0, found = 0;
            for (int i = bars.size() - 1; i >= 0 && found < 20; i--) {
                var b = bars.get(i);
                if (b.date().isAfter(asOf)) continue;
                found++;
                double amount = b.amount() != null ? b.amount().doubleValue() : 0;
                if (amount > 0) { sum += amount; n++; }
            }
            return found >= 20 && n >= 10 && sum / n > 1_000;  // amt 单位万元 → 阈值 1000 万
        } catch (Exception e) { return false; }
    }

    private static int countTradingDays(String code, LocalDate asOf, KlineReadPort store) {
        try {
            var bars = store.query(code, Market.CN, KlinePeriod.DAILY,
                asOf.minusDays(365), asOf);
            if (bars == null) return 0;
            int count = 0;
            for (var b : bars) {
                if (!b.date().isAfter(asOf)) count++;
            }
            return count;
        } catch (Exception e) {
            return 0;
        }
    }
}
