package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.FinIndicator;

import java.util.List;

/**
 * 财报读写端口 —— 在只读端口上加"写入"。
 *
 * <p>为什么写入单独一层：写入方只有历史重放（回放补某天的财报），
 * 而读的消费方很多。把写放进 {@link FundamentalPort} 会让所有读者都拿到一把写钥匙。
 */
public interface FundamentalStorePort extends FundamentalPort {

    /** 写入某只股票的财报指标（幂等覆盖）。 */
    void append(String code, List<FinIndicator> indicators);

    /** 补充最新一期财报的缺失字段；只更新已知字段，空值不覆盖。 */
    default void patchLatest(String code, java.util.Map<String, Double> fields) {}
}
