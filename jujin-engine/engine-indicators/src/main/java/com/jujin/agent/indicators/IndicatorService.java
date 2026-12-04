package com.jujin.agent.indicators;

import com.jujin.agent.indicators.IndicatorViews.BollRow;
import com.jujin.agent.indicators.IndicatorViews.KdjRow;
import com.jujin.agent.indicators.IndicatorViews.MaRow;
import com.jujin.agent.indicators.IndicatorViews.MacdRow;
import com.jujin.agent.indicators.IndicatorViews.Response;
import com.jujin.agent.indicators.IndicatorViews.Row;
import com.jujin.agent.indicators.IndicatorViews.RsiRow;
import com.jujin.agent.storage.KLineBar;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Bridges K-line data to technical indicator computation and JSON-serializable output.
 * Pure computation — no I/O, no state.
 */
public final class IndicatorService {

    private IndicatorService() {}

    /** Compute a named indicator from K-line bars. */
    public static Response compute(String name, List<? extends KLineBar> bars) {
        var d = toOhlcv(bars);
        if (d.closes.isEmpty()) return Response.error("no data");
        return switch (name.toLowerCase()) {
            case "macd" -> {
                var pts = IndicatorCalc.macd(d.closes);
                List<Row> rows = pts.stream().map(p -> (Row) new MacdRow(d.dates.get(p.index()),
                    p.dif(), p.dea(), p.macdHist())).toList();
                yield Response.ok("MACD(12,26,9)", rows);
            }
            case "rsi" -> {
                var vals = IndicatorCalc.rsi(d.closes, 14);
                List<Row> rows = new ArrayList<>();
                for (int i = 0; i < d.dates.size(); i++) rows.add(new RsiRow(d.dates.get(i), vals.get(i)));
                yield Response.ok("RSI(14)", rows);
            }
            case "kdj" -> {
                var pts = IndicatorCalc.kdj(d.highs, d.lows, d.closes);
                List<Row> rows = pts.stream().map(p -> (Row) new KdjRow(d.dates.get(p.index()),
                    p.k(), p.d(), p.j())).toList();
                yield Response.ok("KDJ(9,3,3)", rows);
            }
            case "boll" -> {
                var pts = IndicatorCalc.bollinger(d.closes);
                List<Row> rows = new ArrayList<>();
                for (int i = 0; i < pts.size(); i++) {
                    var p = pts.get(i);
                    rows.add(new BollRow(d.dates.get(i), p.upper(),
                        p.middle(), p.lower(), p.bandwidth()));
                }
                yield Response.ok("BOLL(20,2)", rows);
            }
            case "ma" -> {
                var ma5 = IndicatorCalc.ma(d.closes, 5);
                var ma10 = IndicatorCalc.ma(d.closes, 10);
                var ma20 = IndicatorCalc.ma(d.closes, 20);
                var ma60 = IndicatorCalc.ma(d.closes, 60);
                List<Row> rows = new ArrayList<>();
                for (int i = 0; i < d.dates.size(); i++) {
                    rows.add(new MaRow(d.dates.get(i), ma5.get(i), ma10.get(i),
                        ma20.get(i), ma60.get(i)));
                }
                yield Response.ok("MA(5,10,20,60)", rows);
            }
            default -> Response.error("unknown indicator: " + name
                + " (use: macd, rsi, kdj, boll, ma)");
        };
    }

    // ── Internal helpers ──────────────────────────────────

    private record Ohlcv(List<BigDecimal> closes, List<BigDecimal> highs,
                         List<BigDecimal> lows, List<String> dates) {}

    private static Ohlcv toOhlcv(List<? extends KLineBar> bars) {
        var closes = new ArrayList<BigDecimal>();
        var highs = new ArrayList<BigDecimal>();
        var lows = new ArrayList<BigDecimal>();
        var dates = new ArrayList<String>();
        for (var bar : bars) {
            dates.add(bar.date().toString());
            closes.add(bar.close()); highs.add(bar.high()); lows.add(bar.low());
        }
        return new Ohlcv(closes, highs, lows, dates);
    }



}
