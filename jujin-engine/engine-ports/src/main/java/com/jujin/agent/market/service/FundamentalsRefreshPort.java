package com.jujin.agent.market.service;

import java.util.Collection;

/** quant 所需的基本面按需刷新能力；实现负责网络/缓存，端口只表达语义。 */
@FunctionalInterface
public interface FundamentalsRefreshPort {
    void ensureFresh(String code);

    /**
     * 显式批量刷新：用于 refresh_data(kind=fundamental)。
     * 默认实现退化为 ensureFresh；本地/云端实现应覆盖并返回实际提交/写入只数。
     */
    default int refreshAll(Collection<String> codes) {
        if (codes == null) return 0;
        int n = 0;
        for (String code : codes) {
            ensureFresh(code);
            n++;
        }
        return n;
    }
}
