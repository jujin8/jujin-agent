package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.PortfolioManager.ExitFill;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import com.jujin.agent.quant.contract.Position;

/**
 * 回测每日记录 — 一天的持仓、净值、订单完整快照。
 *
 * <p>{@code exitFills} 记录退出订单的实际成交信息（code → 股数 + 价格）。
 * 普通买入/卖出按收盘价计价，无需特殊字段；
 * 但退出（Exit）按次日开盘价成交，（例如策略持有的排单在收盘前未被成交，
 * 实际平仓通过 {@code FillModel.nextOpen()} 完成），
 * 此时 {@code Order.Exit} 中不含实际成交价/股数，
 * 需要从 {@link PortfolioManager#exitFills()} 反查实际成交数据。
 */
public record DailyRecord(
    LocalDate      date,
    double         nav,               // 当日总资产
    double         benchmarkNav,       // 基准累计净值
    double         cash,               // 现金余额
    double         positionValue,      // 持仓市值
    double         fees,               // 当日费用
    List<Position> positions,          // 当日收市后持仓
    List<Order>    orders,             // 当日执行的订单
    Map<String, ExitFill> exitFills    // 退出成交信息(code→股数+价格)
) {
    public DailyRecord(LocalDate date, double nav, double benchmarkNav,
                       double cash, double positionValue, double fees,
                       List<Position> positions, List<Order> orders) {
        this(date, nav, benchmarkNav, cash, positionValue, fees, positions, orders, Map.of());
    }

    /** 查询某股票的当日成交信息（供序列化与绩效分析）。 */
    PortfolioManager.ExitFill exitFillOf(String code) {
        return exitFills != null ? exitFills.get(code) : null;
    }

    public Map<String, Object> toJson() {
        return toJson(1.0);
    }

    /**
     * 序列化。money 字段按 {@code base}(初始资金)归一化为 1.0 基准的净值指数，
     * 使前端「组合净值」与「基准净值」(始终 1.0 起)同尺度可比——
     * 与内部使用的真实资金规模解耦（真实规模只用于日志里的真实股数/金额）。
     */
    public Map<String, Object> toJson(double base) {
        double b = base > 0 ? base : 1.0;
        var m = new LinkedHashMap<String, Object>();
        m.put("date", date.toString());
        m.put("nav", Math.round(nav / b * 10000) / 10000.0);
        m.put("benchmarkNav", Math.round(benchmarkNav * 10000) / 10000.0);
        m.put("cash", Math.round(cash / b * 10000) / 10000.0);
        m.put("positionValue", Math.round(positionValue / b * 10000) / 10000.0);
        m.put("fees", Math.round(fees / b * 100000) / 100000.0);
        m.put("positionCount", positions.size());
        // 日级信号：有买卖直接反映，持仓无操作则为 HOLD
        String daySignal;
        if (!orders.isEmpty()) {
            boolean hasBuy = orders.stream().anyMatch(o -> o instanceof Order.Enter
                || (o instanceof Order.Adjust a && a.type() == AdjustType.ADD));
            daySignal = hasBuy ? "BUY" : "SELL";
        } else if (!positions.isEmpty()) {
            daySignal = "HOLD";
        } else {
            daySignal = "IDLE";
        }
        m.put("signal", daySignal);
        if (!orders.isEmpty()) {
            m.put("orders", orders.stream().map(this::orderToJson).toList());
        }
        if (!positions.isEmpty()) {
            m.put("positions", positions.stream().map(this::posToJson).toList());
        }
        return m;
    }

    private Map<String, Object> orderToJson(Order o) {
        var m = new LinkedHashMap<String, Object>();
        switch (o) {
            case Order.Enter e -> {
                m.put("type", "ENTER");
                m.put("signal", "BUY");
                m.put("code", e.code());
                m.put("name", e.name());
                // 从持仓中取实际执行股数（策略订单 shares 可能为 0，由 PM 计算）
                double actualShares = positions.stream()
                    .filter(p -> p.code().equals(e.code()))
                    .findFirst().map(Position::shares).orElse(e.shares());
                m.put("shares", Math.round(actualShares));
                // 实际成交价（含滑点）优先 — 与 Exit 一致; 无成交记录时退回决策价
                var fill = exitFillOf(e.code());
                m.put("price", fill != null
                    ? Math.round(fill.price() * 100) / 100.0
                    : Math.round(e.price() * 100) / 100.0);
                m.put("reason", e.reason());
            }
            case Order.Exit x -> {
                m.put("type", "EXIT");
                m.put("signal", "SELL");
                m.put("code", x.code());
                m.put("reason", x.reason().name());
                m.put("detail", x.detail());
                // 从 exitFills 反查实际成交数据 — Exit 订单按次日开盘价成交，
                // Order.Exit 本身不含实际价格/股数，需从 PortfolioManager 的
                // exitFills map 中取 fill（由 BacktestEngine 在 apply 后捕获传入）
                var fill = exitFillOf(x.code());
                if (fill != null) {
                    m.put("name", fill.name());
                    m.put("shares", Math.round(fill.shares()));
                    m.put("price", Math.round(fill.price() * 100) / 100.0);
                }
            }
            case Order.Adjust a -> {
                m.put("type", "ADJUST");
                m.put("signal", a.type() == AdjustType.ADD ? "ADD" : "REDUCE");
                m.put("code", a.code());
                m.put("delta", Math.round(a.deltaRatio() * 100) / 100.0);
                m.put("direction", a.type().name());
                m.put("reason", a.reason());
                var fill = exitFillOf(a.code());
                if (fill != null) {
                    m.put("name", fill.name());
                    m.put("shares", Math.round(fill.shares()));
                    m.put("price", Math.round(fill.price() * 100) / 100.0);
                }
            }
            default -> {}
        }
        return m;
    }

    private Map<String, Object> posToJson(Position p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", p.code());
        m.put("name", p.name());
        m.put("shares", Math.round(p.shares()));
        m.put("avgCost", Math.round(p.avgCost() * 100) / 100.0);
        m.put("currentPrice", Math.round(p.currentPrice() * 100) / 100.0);
        m.put("returnPct", Math.round(p.returnPct() * 10000) / 10000.0);
        m.put("days", p.holdingDays(date));
        return m;
    }
}
