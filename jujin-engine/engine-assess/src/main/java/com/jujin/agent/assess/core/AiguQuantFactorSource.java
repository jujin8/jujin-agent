package com.jujin.agent.assess.core;

import com.jujin.agent.storage.Market;

/**
 * 艾古策略级量化因子源（SPI）— 供观察员等 LLM 节点消费回测域
 * {@code FactorEngine} 计算的理论因子（有效放量/量K线结构/逆常性/
 * 三波透支/北斗浪位等）。
 *
 * <p>依赖方向说明：analyst 不依赖 quant——本接口定义在 analyst，
 * 实现由 app 装配层（可见两个模块）以适配器绑定；未绑定时使用
 * {@link #NONE} 空实现，观察员自动降级为仅用 {@link AiguFactorSnapshot}。
 */
public interface AiguQuantFactorSource {

    /**
     * 计算指定股票的策略级艾古因子并格式化为文本段落。
     *
     * @return 因子文本（含理论语义标签），数据不足或引擎不可用时返回 null
     */
    String compute(String code, Market market);

    /** 空实现 — 未绑定真实源时的降级。 */
    AiguQuantFactorSource NONE = (code, market) -> null;
}
