package com.jujin.agent.cloud.store.market;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.FactorPoint;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 单股复权因子点进程内缓存。
 *
 * <p>回测在一天内会反复取同一股票的历史序列（持仓止损、候选 R1 评估），
 * 每取一次都重查 {@code cloud_adj_factor} 是纯重复。缓存按 active ingest 分代：
 * ingest 变化整体失效；live ingest 原地替换某股因子时由写入方按代码失效。
 *
 * <p>只缓存读取结果，不持有连接或事务；loader 自己负责查询。
 */
public final class AdjFactorPointCache {

    private final ConcurrentHashMap<String, List<FactorPoint>> points = new ConcurrentHashMap<>();

    /** 当前缓存所属的 active ingest；变化即整体失效。 */
    private volatile long ingestId = Long.MIN_VALUE;

    /** 命中返回缓存；未命中用 loader 加载并写入。loader 不得返回 null。 */
    public List<FactorPoint> get(long ingestId, String code, Market market,
                                 Supplier<List<FactorPoint>> loader) {
        if (ingestId != this.ingestId) {
            synchronized (this) {
                if (ingestId != this.ingestId) {
                    points.clear();
                    this.ingestId = ingestId;
                }
            }
        }
        return points.computeIfAbsent(key(ingestId, code, market),
            k -> List.copyOf(loader.get()));
    }

    /** live ingest 原地替换某股因子后调用。 */
    public void invalidate(long ingestId, String code, Market market) {
        points.remove(key(ingestId, code, market));
    }

    /** 当前缓存条目数（测试/诊断用）。 */
    public int size() {
        return points.size();
    }

    private static String key(long ingestId, String code, Market market) {
        return ingestId + "|" + market.name() + "|" + code;
    }
}
