package com.jujin.agent.quant.contract;

import com.jujin.agent.market.index.StockCatalogPort;

import java.time.LocalDate;
import com.jujin.agent.storage.port.KlineReadPort;

/**
 * 选股宇宙过滤器接口 — 定义股票可交易性和流动性的检查规则。
 *
 * <p>默认实现 {@link #defaultFilter()} 包含完整的 A 股过滤逻辑。
 */
public interface UniverseFilter {

    /** 快速判断: 股票名称是否 ST/*ST/退市。 */
    boolean isStStock(String name);

    /** 股票是否可交易: 非ST、上市≥60天、未长期停牌。 */
    boolean isTradeable(String code, String name, LocalDate asOf,
                        StockCatalogPort index, KlineReadPort store);

    /** 流动性门槛: 近20日均成交额 > 1000万。 */
    boolean isLiquid(String code, LocalDate asOf, KlineReadPort store);

    /** A 股默认过滤实现。 */
    public static UniverseFilter defaultFilter() { return DefaultFilter.INSTANCE; }
}
