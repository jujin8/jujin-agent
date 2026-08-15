package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.backtest.MarketSnapshot;

import java.util.ArrayList;
import java.util.List;

/**
 * 订单执行器 — 组合目标 → 订单（LEAN Execution model 语义）。
 *
 * <p>只做机械翻译，不含任何决策。价格在此注入（目标本身无价格 —
 * 从快照取当日收盘参考价，实际成交价由引擎次日开盘 + 滑点决定）。
 */
public final class OrderExecution {

    public List<Order> toOrders(List<PortfolioTarget> targets, MarketSnapshot snapshot) {
        var orders = new ArrayList<Order>(targets.size());
        for (var t : targets) {
            double price = snapshot.price(t.code());
            switch (t.action()) {
                case ENTER -> orders.add(new Order.Enter(t.code(), t.name(), t.mode(), 0, price, t.tag()));
                case EXIT -> orders.add(new Order.Exit(t.code(), t.reason(), t.detail()));
                case ADD -> orders.add(new Order.Adjust(t.code(), AdjustType.ADD, t.ratio(), t.tag()));
                case REDUCE -> orders.add(new Order.Adjust(t.code(), AdjustType.REDUCE, t.ratio(), t.tag()));
            }
        }
        return orders;
    }
}
