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
     *
     * <p>单遍按订单执行顺序处理（修复：旧实现"先全部 ADD 再处理退出"的两遍结构，
     * 会在同日先减后加时用被污染的持仓成本计算盈亏；且 Enter 从不维护状态，
     * 仅靠 positions 快照兜底）。
     * <ul>
     *   <li>Enter / Adjust.ADD — 以实际成交更新成本/股数/入场日</li>
     *   <li>REDUCE — 按当前成本记一笔部分平仓，剩余股数保留</li>
     *   <li>Exit — 按当前成本记一笔全额平仓，清空状态</li>
     * </ul>
     * 注意：{@code DailyRecord.exitFills} 按 code 存单值，同日同股多笔成交
     * （如 Exit 后同日再 Enter）时只保留最后一笔——该场景的明细精度受数据模型限制。
     */
    public static List<Map<String, Object>> collectTrades(List<DailyRecord> records, double initialCapital) {
        var avgCost = new java.util.HashMap<String, Double>();
        var shares = new java.util.HashMap<String, Double>();
        var entryDate = new java.util.HashMap<String, java.time.LocalDate>();
        var out = new ArrayList<Map<String, Object>>();
        double b = initialCapital > 0 ? initialCapital : 1.0;

        for (var r : records) {
            for (var o : r.orders()) {
                // 买入类：维护持仓状态（成本加权 + 入场日）
                if (o instanceof Order.Enter e) {
                    var fill = r.exitFillOf(e.code());
                    if (fill == null || fill.shares() <= 0) continue;
                    double oldC = avgCost.getOrDefault(e.code(), 0.0);
                    double oldS = shares.getOrDefault(e.code(), 0.0);
                    double newS = oldS + fill.shares();
                    avgCost.put(e.code(), newS > 0 ? (oldC * oldS + fill.price() * fill.shares()) / newS : oldC);
                    shares.put(e.code(), newS);
                    entryDate.putIfAbsent(e.code(), r.date());
                    continue;
                }
                if (o instanceof Order.Adjust a && a.type() == AdjustType.ADD) {
                    var fill = r.exitFillOf(a.code());
                    if (fill == null || fill.shares() <= 0) continue;
                    double oldC = avgCost.getOrDefault(a.code(), 0.0);
                    double oldS = shares.getOrDefault(a.code(), 0.0);
                    double newS = oldS + fill.shares();
                    avgCost.put(a.code(), newS > 0 ? (oldC * oldS + fill.price() * fill.shares()) / newS : oldC);
                    shares.put(a.code(), newS);
                    continue;
                }
                // 平仓类：REDUCE 部分 / Exit 全额
                boolean fullExit;
                String reason;
                String detail;
                String code;
                if (o instanceof Order.Exit x) {
                    code = x.code(); reason = x.reason().name(); detail = x.detail(); fullExit = true;
                } else if (o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE) {
                    code = a.code(); reason = "REDUCE"; detail = a.reason(); fullExit = false;
                } else {
                    continue;
                }
                var fill = r.exitFillOf(code);
                if (fill == null) continue;
                double qty = Math.abs(fill.shares());   // REDUCE 的 fill 股数为负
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
                // 状态推进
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
            // 跨日持仓以当日快照为准（覆盖成本/股数，保留首个入场日）
            for (var pos : r.positions()) {
                avgCost.put(pos.code(), pos.avgCost());
                shares.put(pos.code(), pos.shares());
                entryDate.putIfAbsent(pos.code(), pos.entryDate());
            }
        }
        return out;
    }
}
