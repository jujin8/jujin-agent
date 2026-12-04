package com.jujin.agent.quant.contract;

import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.quant.factor.FactorEngine;

import java.time.LocalDate;
import java.util.List;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;

/**
 * 策略自检上下文 — 基座（StrategyHealthService）提供的只读数据访问。
 *
 * <p>插件在 {@link StrategyPlugin#quickCheck}/{@link StrategyPlugin#fullCheck}
 * 中只读这些数据判断自身能否正常运行，不持有任何依赖。
 */
public interface SelfCheckContext {

    /** 预计算因子库（H2）；未配置时为 null。 */
    FactorStorePort precomputedStore();

    /** 股票索引（元信息/身份解析）。 */
    StockCatalogPort index();

    /** K 线存储。 */
    KlineReadPort klineStore();

    /** 因子引擎（实时补算能力）。 */
    FactorEngine factorEngine();

    /** 最新的已计算因子交易日（precomputed 库有数据的最近日期）。 */
    LocalDate latestFactorDate();

    /** 采样股票代码（基座从 StockCatalogPort 抽取，用于 K 线窗口/干跑检查）。 */
    List<String> sampleCodes();
}
