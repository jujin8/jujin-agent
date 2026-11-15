package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.AiguStrategyDef;

/**
 * 艾古策略插件 — 纯技术形态驱动（量价行为+路线图+逆击）。
 *
 * <p>无专属门控/后处理，形态识别全部在因子层与交易意图层完成。
 */
public final class AiguPlugin extends AiguPluginBase {

    public AiguPlugin() {
        super(AiguStrategyDef.ID, AiguStrategyDef.LABEL, AiguStrategyDef.DESCRIPTION,
            AiguPattern.Mode.CURRENT);
    }
}
