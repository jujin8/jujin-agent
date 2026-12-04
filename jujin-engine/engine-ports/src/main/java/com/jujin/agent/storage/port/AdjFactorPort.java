package com.jujin.agent.storage.port;

import com.jujin.agent.storage.Market;

import java.util.List;

/**
 * 复权因子变化点读取端口。
 *
 * <p>只暴露"取变化点"，不含写入 —— 写入属于采集侧（{@code AdjFactorStore.save}）。
 * 量能口径对齐等场景需要事件粒度（从相邻点比值还原单次除权），所以给的是完整序列。
 */
public interface AdjFactorPort {

    /** 变化点序列（日期升序；无记录返回空）。 */
    List<FactorPoint> points(String code);

    /** 是否存在该市场的变化点；默认只支持 CN。 */
    default boolean hasFactors(String code, Market market) {
        return market == Market.CN && !points(code).isEmpty();
    }
}
