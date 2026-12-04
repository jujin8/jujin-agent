package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.contract.StrategyParams.TradeParams;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;

/**
 * 风控执行器门面 — 编排组合构建（PortfolioConstruction）与订单执行（OrderExecution）。
 *
 * <p><strong>会话级状态。</strong>止盈追踪状态（峰值收益、阶梯级别）必须按回测会话隔离：
 * 多虚拟线程并发回测同一股票时，静态共享状态会互相覆盖（历史缺陷）。
 * 每次回测创建一个 {@link RiskState}，随会话销毁。
 *
 * <p>层级对齐 LEAN Algorithm Framework:
 * Intent（信号） → {@link PortfolioConstruction}（组合构建, 产出 PortfolioTarget）
 * → {@link OrderExecution}（执行, 产出 Order）。
 */
public final class RiskManager {

    /**
     * 回测会话级风控状态 — 追踪每只持仓的峰值收益和上次阶梯止盈级别。
     * 由调用方（SignalProvider 工厂）每次回测创建一份。
     */
    public static final class RiskState {
        private final Map<String, Double> peakGain = new HashMap<>();
        private final Map<String, Integer> partialLevel = new HashMap<>(); // 0=未触发, 1=50%级, 2=100%级

        public void updatePeak(String code, double gain) {
            peakGain.merge(code, gain, Math::max);
        }

        public double peakOf(String code) { return peakGain.getOrDefault(code, 0.0); }

        public int levelOf(String code) { return partialLevel.getOrDefault(code, 0); }

        public void setLevel(String code, int level) { partialLevel.put(code, level); }

        public void reset(String code) {
            peakGain.remove(code);
            partialLevel.remove(code);
        }

        public boolean isEmpty() { return peakGain.isEmpty() && partialLevel.isEmpty(); }
    }

    private final RiskState state;
    private final PortfolioConstruction construction;
    private final OrderExecution execution;

    /** 独立会话状态（推荐 — 每次回测 new 一个 RiskManager）。 */
    public RiskManager() { this(new RiskState()); }

    /** 显式传入共享状态（多策略共用一个状态实例）。 */
    public RiskManager(RiskState state) {
        this(state, new PortfolioConstruction(), new OrderExecution());
    }

    /** 全依赖注入（测试/定制执行器用）。 */
    public RiskManager(RiskState state, PortfolioConstruction construction, OrderExecution execution) {
        this.state = state;
        this.construction = construction;
        this.execution = execution;
    }

    /** 当前会话状态（诊断/测试用）。 */
    public RiskState state() { return state; }

    /**
     * 执行策略意图为订单。
     * <p>组合构建（止盈/止损/槽位）→ 订单翻译，与单策略/多策略路径共用。
     */
    public List<Order> execute(Intent intent, DateContext ctx, TradeParams tp) {
        var targets = construction.build(intent, ctx, tp, state);
        return execution.toOrders(targets, ctx.snapshot());
    }
}
