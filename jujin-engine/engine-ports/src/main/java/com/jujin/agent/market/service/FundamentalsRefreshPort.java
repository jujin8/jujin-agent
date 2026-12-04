package com.jujin.agent.market.service;

/** quant 所需的基本面按需刷新能力；实现负责网络/缓存，端口只表达语义。 */
@FunctionalInterface
public interface FundamentalsRefreshPort {
    void ensureFresh(String code);
}
