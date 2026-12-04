package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

/**
 * 全市场总市值读取端口 —— 板块的市值加权原料。
 *
 * <p>数据来自估值表（`valuation` payload 里的 `totalMcap`）。不同日期的覆盖
 * 可能不同：请求日没有数据时，实现返回该日之前最近一份，并如实带出实际日期。
 */
public interface MarketCapPort {

    /** 某日全市场总市值（code → 元）；date 是实际使用的数据日期。 */
    record Caps(LocalDate date, Map<String, Double> byCode) {}

    Optional<Caps> marketCaps(LocalDate dateOrNull);
}
