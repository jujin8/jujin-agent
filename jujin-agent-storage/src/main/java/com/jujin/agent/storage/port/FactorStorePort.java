package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

/**
 * 预计算因子的读写端口 —— 回测/评分只从这里取，"H2 里长什么样"与它们无关。
 *
 * <p>三方法对应回测热路径的三种取法：按日横截面（全市场）、按日技术指标、
 * 按股票+日点查。写入与预计算属于 {@code PrecomputedFactorStore} 自己的职责。
 */
public interface FactorStorePort {

    /**
     * 因子数据的**语义版本** —— 数值口径变化时递增，用于让评分缓存整体失效。
     *
     * <p>放在端口上而不是实现类上：它的消费方是"用因子算分"的人（评分缓存键），
     * 不是存储实现。数值定义仍由实现类维护（{@code PrecomputedFactorStore.DATA_VERSION}）。
     */
    int DATA_VERSION = com.jujin.agent.storage.db.PrecomputedFactorStore.DATA_VERSION;


    /** 某日全市场的因子横截面（code → 因子名 → 值）。 */
    Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf);

    /** 某日全市场的技术指标（MACD/RSI/BOLL 等，来自独立的 tech_indicators 表）。 */
    Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf);

    /** 单只股票某日的因子。 */
    Map<String, Double> getFactors(String code, LocalDate asOf);

    /** 已有的因子日期（升序）。 */
    java.util.List<LocalDate> availableDates();

    /** 最新的因子日期。 */
    java.util.Optional<LocalDate> latestAvailableDate();

    /** 因子总数（覆盖度自检用）。 */
    long totalFactorCount();

    /** 批量写入因子（预计算产物回填）。 */
    void upsertFactorsBatch(java.util.List<FactorRow> rows);

    /** 批量写入技术指标。 */
    void upsertTechBatch(java.util.List<TechRow> rows);

    /** 清空全部因子（重置预计算，见 POST /api/precompute/reset）。 */
    void truncateAll();
}
