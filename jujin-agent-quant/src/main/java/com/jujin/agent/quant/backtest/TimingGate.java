package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.EntryMode;
import com.jujin.agent.quant.backtest.trade.Order;

import java.util.ArrayList;
import java.util.List;

/**
 * 市场择时门控 — 按每日市场择时分（timingScore, 0-100）对新开仓/加仓订单降级或拦截。
 *
 * <p>四档阈值（默认 75/60/45）：
 * <ul>
 *   <li>{@code timingScore ≥ full} — 满仓，订单不变</li>
 *   <li>{@code half ≤ timingScore < full} — 半仓（入场降为 SCALING 0.5 倍）</li>
 *   <li>{@code caution ≤ timingScore < half} — 谨慎（入场降为 QUARTER 0.25 倍）</li>
 *   <li>{@code timingScore < caution} — 空仓，拦截全部新开仓/加仓</li>
 * </ul>
 *
 * <p>卖出类订单（止盈/止损/反转/减仓）永不拦截 — 风控优先。
 * 价值策略（逆向逻辑）默认豁免，见 {@link #exemptStrategy(String)}。
 */
public final class TimingGate {

    /** 满仓阈值 — timingScore 达到该值允许全额建仓。 */
    private final double fullThreshold;
    /** 半仓阈值 — timingScore 达到该值允许半仓建仓。 */
    private final double halfThreshold;
    /** 谨慎阈值 — timingScore 低于该值不开新仓。 */
    private final double cautionThreshold;

    public TimingGate(double fullThreshold, double halfThreshold, double cautionThreshold) {
        this.fullThreshold = fullThreshold;
        this.halfThreshold = halfThreshold;
        this.cautionThreshold = cautionThreshold;
    }

    public double fullThreshold() { return fullThreshold; }
    public double halfThreshold() { return halfThreshold; }
    public double cautionThreshold() { return cautionThreshold; }

    /**
     * 策略是否豁免门控。
     * <ul>
     *   <li>value — 逆向逻辑：弱市正是买入时（越跌越买）</li>
     *   <li>aigu — 艾古"反者道之动"买点正是市场绝望时个股先启动（2022-10/2023-08
     *       底部盈利单实测被 <45 阈值误拦，门控净效果为负）</li>
     * </ul>
     */
    public static boolean exemptStrategy(String strategyId) {
        return "value".equals(strategyId) || "aigu".equals(strategyId);
    }

    /** 按当日市场择时分过滤订单：买入降级/拦截，卖出原样放行。 */
    public List<Order> filter(List<Order> orders, double timingScore) {
        if (timingScore >= fullThreshold || orders.isEmpty()) return orders;
        var out = new ArrayList<Order>(orders.size());
        for (var o : orders) {
            if (o instanceof Order.Enter e) {
                if (timingScore < cautionThreshold) continue;  // 空仓: 不开新仓
                EntryMode mode = timingScore < halfThreshold ? EntryMode.QUARTER : EntryMode.SCALING;
                out.add(new Order.Enter(e.code(), e.name(), mode, e.shares(), e.price(), e.reason()));
            } else if (o instanceof Order.Adjust a && a.type() == AdjustType.ADD) {
                if (timingScore < cautionThreshold) continue;  // 空仓: 不加仓
                double ratio = timingScore < halfThreshold ? a.deltaRatio() * 0.25 : a.deltaRatio() * 0.5;
                out.add(new Order.Adjust(a.code(), a.type(), ratio, a.reason()));
            } else {
                out.add(o);  // Exit / REDUCE: 风控优先不拦截
            }
        }
        return out;
    }
}