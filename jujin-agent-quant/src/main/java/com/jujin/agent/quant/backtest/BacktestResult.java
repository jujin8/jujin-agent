package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.Order;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测完整结果 — 配置 + 逐日记录 + 绩效指标。
 */
public record BacktestResult(
    BacktestConfig       config,
    String               strategyId,         // 使用的策略id (momentum/value/garp)
    List<DailyRecord>    records,            // 逐日记录
    BacktestMetrics      metrics             // 汇总指标
) {
    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("config", config.toJson());
        m.put("strategyId", strategyId);
        m.put("metrics", metrics.toJson());
        m.put("records", records.stream().map(r -> r.toJson(config.initialCapital())).toList());
        m.put("trades", collectTrades(records, config.initialCapital()));
        return m;
    }

    /**
     * 逐笔平仓交易明细 — 从 {@link DailyRecord} 的订单与成交反推每笔实现盈亏。
     * ADD 只调整成本；Exit/REDUCE 各记一笔平仓（含入场价、持有天数、出场原因）。
     */
    static List<Map<String, Object>> collectTrades(List<DailyRecord> records, double initialCapital) {
        var avgCost = new java.util.HashMap<String, Double>();
        var shares = new java.util.HashMap<String, Double>();
        var entryDate = new java.util.HashMap<String, java.time.LocalDate>();
        var out = new ArrayList<Map<String, Object>>();
        double b = initialCapital > 0 ? initialCapital : 1.0;

        for (var r : records) {
            // 1. ADD 调整成本（先于退出处理 — 同一批内先加后减）
            for (var o : r.orders()) {
                if (o instanceof Order.Adjust a && a.type() == AdjustType.ADD) {
                    var fill = r.exitFillOf(a.code());
                    if (fill == null) continue;
                    double oldC = avgCost.getOrDefault(a.code(), 0.0);
                    double oldS = shares.getOrDefault(a.code(), 0.0);
                    double newS = oldS + fill.shares();
                    avgCost.put(a.code(), newS > 0 ? (oldC * oldS + fill.price() * fill.shares()) / newS : oldC);
                    shares.put(a.code(), newS);
                }
            }
            // 2. 平仓（Exit 全额 / REDUCE 部分）— 股数以实际成交为准
            for (var o : r.orders()) {
                String code;
                String reason;
                String detail;
                boolean fullExit;
                if (o instanceof Order.Exit x) {
                    code = x.code(); reason = x.reason().name(); detail = x.detail();
                    fullExit = true;
                } else if (o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE) {
                    code = a.code(); reason = "REDUCE"; detail = a.reason();
                    fullExit = false;
                } else {
                    continue;
                }
                var fill = r.exitFillOf(code);
                if (fill == null) continue;
                double qty = Math.abs(fill.shares());
                if (qty <= 0) continue;
                double c = avgCost.getOrDefault(code, 0.0);
                double pnl = (fill.price() - c) * qty;
                var entry = entryDate.get(code);
                int holdingDays = entry != null
                    ? (int) java.time.temporal.ChronoUnit.DAYS.between(entry, r.date()) : 0;
                var m = new LinkedHashMap<String, Object>();
                m.put("date", r.date().toString());
                m.put("code", code);
                m.put("name", fill.name());
                m.put("exitReason", reason);
                m.put("detail", detail != null ? detail : "");
                m.put("shares", Math.round(qty));
                m.put("entryPrice", Math.round(c * 100) / 100.0);
                m.put("exitPrice", Math.round(fill.price() * 100) / 100.0);
                m.put("pnl", Math.round(pnl * 100) / 100.0);
                m.put("pnlPct", c > 0 ? Math.round(pnl / (c * qty) * 10000) / 100.0 : 0.0);
                m.put("holdingDays", holdingDays);
                m.put("pnlPctOfCapital", Math.round(pnl / b * 10000) / 100.0);
                out.add(m);
                // 状态推进：Exit 移除，REDUCE 保留剩余
                if (fullExit) {
                    avgCost.remove(code); shares.remove(code); entryDate.remove(code);
                } else {
                    double left = shares.getOrDefault(code, 0.0) - qty;
                    if (left <= 0) {
                        avgCost.remove(code); shares.remove(code); entryDate.remove(code);
                    } else {
                        shares.put(code, left);
                    }
                }
            }
            // 3. 持仓状态推进（新入场）
            for (var p : r.positions()) {
                avgCost.put(p.code(), p.avgCost());
                shares.put(p.code(), p.shares());
                entryDate.putIfAbsent(p.code(), p.entryDate());
            }
        }
        return out;
    }
}
