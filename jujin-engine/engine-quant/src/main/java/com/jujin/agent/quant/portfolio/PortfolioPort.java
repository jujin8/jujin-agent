package com.jujin.agent.quant.portfolio;

import com.jujin.agent.storage.Market;

import java.math.BigDecimal;

/**
 * 组合服务端口 —— 所有操作显式带 accountId。
 *
 * <p>本地实现是 {@link PortfolioService} 的单账户绑定内存态；云端实现可以对接
 * 共享存储。端口不暴露“当前账户”，也不提供无账户参数的便捷重载。
 *
 * <p>诊断结果不进入本端口：调用方先把评级映射成 {@link TradeIntent}，
 * 组合领域只处理中性的成交意图。
 */
public interface PortfolioPort {

    PortfolioState state(String accountId);

    /** 按评级意图成交；HOLD/仓位 0/无价格/无持仓卖出返回 null，不落盘。 */
    Trade apply(String accountId, TradeIntent intent, Market market);

    /**
     * 手工记一笔虚拟组合交易（不接券商）。
     *
     * <p>规则与 {@link #apply} 相同并更严格：禁止卖空/超卖，买入不得超过现金，
     * 费用沿用 A 股模型，CAS/并发保存不绕过。失败抛 {@link IllegalArgumentException}
     * 且不落盘。
     */
    Trade recordTrade(String accountId, String code, String name, TradeSide side,
                      int shares, BigDecimal price, Market market, String reason);
}
