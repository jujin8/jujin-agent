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

    PortfolioService.PortfolioState state(String accountId);

    PortfolioService.Trade execute(String accountId, DiagnosisResult result,
                                   BigDecimal currentPrice, Market market);
}
