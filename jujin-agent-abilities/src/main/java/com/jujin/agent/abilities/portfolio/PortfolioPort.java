package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.Market;

import java.math.BigDecimal;

/**
 * 组合存储端口 —— 所有操作显式带 accountId。
 *
 * <p>本地实现是 {@link PortfolioService} 的单账户绑定内存态；云端实现可以对接 BFF
 * 的持仓快照或共享库。端口不暴露“当前账户”，也不提供无账户参数的便捷重载。
 */
public interface PortfolioPort {

    /** 手动记账方向（与诊断驱动的 position% 是两条入口，但共用同一份费用/持仓/持久化）。 */
    enum Side { BUY, SELL }

    PortfolioService.PortfolioState state(String accountId);

    PortfolioService.Trade execute(String accountId, DiagnosisResult result,
                                   BigDecimal currentPrice, Market market);

    /**
     * 手工记一笔虚拟组合交易（不接券商）。
     *
     * <p>规则与 {@link #execute} 相同并更严格：禁止卖空/超卖，买入不得超过现金，
     * 费用沿用 A 股模型，CAS/并发保存不绕过。失败抛 {@link IllegalArgumentException}
     * 且不落盘。
     */
    PortfolioService.Trade recordTrade(String accountId, String code, String name, Side side,
                                       int shares, BigDecimal price, Market market, String reason);
}
