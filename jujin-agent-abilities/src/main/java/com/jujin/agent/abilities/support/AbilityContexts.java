package com.jujin.agent.abilities.support;

import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;

/**
 * {@link AbilityContext} → 领域类型（账户 / 市场）的**唯一转换**。
 *
 * <p>Market/Portfolio/Document/Diagnosis 四个 ability 各自写过一份相同的
 * {@code accountOf/marketOf}。只要其中一处改了 fallback（例如默认市场），
 * 同一句话在不同工具里就会落到不同账户/市场 —— 这种漂移不会报错。
 */
public final class AbilityContexts {

    private AbilityContexts() {}

    /** 账户上下文；defaultMarket 取当前请求市场（AbilityContext 已保证非空）。 */
    public static AccountContext accountOf(AbilityContext ctx) {
        return new AccountContext(ctx.accountId(), ctx.accountName(), null, marketOf(ctx));
    }

    public static Market marketOf(AbilityContext ctx) {
        return Market.valueOf(ctx.market());
    }
}
