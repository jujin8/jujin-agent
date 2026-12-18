package com.jujin.agent.local.market.screener;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.storage.Market;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Screener that detects MA golden cross (short MA crosses above long MA).
 *
 * <p>均线由腾讯前复权日 K 在本地计算；不再依赖已不可用的百度预计算 MA 字段。
 */
public final class MaGoldenCrossScreener {

    private final TencentFqKLineClient kline;

    public MaGoldenCrossScreener(TencentFqKLineClient kline) {
        this.kline = Objects.requireNonNull(kline, "kline");
    }

    public String name() { return "MA Golden Cross"; }

    public List<ScoringSignal> screen(List<GlobalQuote> quotes) {
        List<ScoringSignal> results = new ArrayList<>();
        for (var q : quotes) {
            try {
                var bars = kline.fetch(q.code(), Market.CN,
                    MarketTime.today().minusDays(80), MarketTime.today());
                if (bars.size() < 21) continue;
                checkCross("MA5↑MA20", bars, 5, 20, q.code()).ifPresent(results::add);
                checkCross("MA5↑MA10", bars, 5, 10, q.code()).ifPresent(results::add);
                checkCross("MA10↑MA20", bars, 10, 20, q.code()).ifPresent(results::add);
            } catch (IOException | InterruptedException ignored) {}
        }
        return results;
    }

    private Optional<ScoringSignal> checkCross(String label,
            List<TencentFqKLineClient.TencentFqKLine> bars,
            int fastWindow, int slowWindow, String code) {
        int last = bars.size() - 1;
        BigDecimal pf = ma(bars, last - 1, fastWindow), ps = ma(bars, last - 1, slowWindow);
        BigDecimal cf = ma(bars, last, fastWindow), cs = ma(bars, last, slowWindow);
        if (pf == null || ps == null || cf == null || cs == null) return Optional.empty();

        if (pf.compareTo(ps) <= 0 && cf.compareTo(cs) > 0) {
            BigDecimal sep = cf.subtract(cs).divide(cs, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
            int score = Math.min(100, Math.max(30, sep.intValue() * 2 + 50));
            return Optional.of(new ScoringSignal(code, name(),
                BigDecimal.valueOf(score),
                label + " golden cross on " + bars.get(last).date(), bars.get(last).date()));
        }
        return Optional.empty();
    }

    /** 以 {@code endExclusive} 为终点（不含）向前取 window 根收盘价。 */
    private static BigDecimal ma(List<TencentFqKLineClient.TencentFqKLine> bars,
                                 int endExclusive, int window) {
        int start = endExclusive - window + 1;
        if (start < 0 || endExclusive >= bars.size()) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = start; i <= endExclusive; i++) {
            var close = bars.get(i).close();
            if (close == null) return null;
            sum = sum.add(close);
        }
        return sum.divide(BigDecimal.valueOf(window), 4, RoundingMode.HALF_UP);
    }
}
