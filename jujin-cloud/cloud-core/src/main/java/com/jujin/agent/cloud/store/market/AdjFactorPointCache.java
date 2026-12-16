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

    /** 当前缓存所属代数（ingest + live revision）；变化即整体失效。 */
    private volatile String generation = "";

    /** 命中返回缓存；未命中用 loader 加载并写入。loader 不得返回 null。 */
    public List<FactorPoint> get(long ingestId, String code, Market market,
                                 Supplier<List<FactorPoint>> loader) {
        return getGeneration(String.valueOf(ingestId), code, market, loader);
    }

    /**
     * 带 live revision 的读取：其他副本原地更新 live ingest 后 revision 递增，
     * 本副本下次读取自动切代重加载，不会永久停在旧因子。
     */
    public List<FactorPoint> get(long ingestId, long revision, String code, Market market,
                                 Supplier<List<FactorPoint>> loader) {
        return getGeneration(ingestId + ":" + revision, code, market, loader);
    }

    private synchronized List<FactorPoint> getGeneration(String generation, String code,
                                                         Market market,
                                                         Supplier<List<FactorPoint>> loader) {
        if (!generation.equals(this.generation)) {
            points.clear();
            this.generation = generation;
        }
        String key = key(generation, code, market);
        var cached = points.get(key);
        if (cached != null) return cached;
        // 加载与失效/切代串行：否则 in-flight loader 可能把旧结果写回已清空的缓存。
        var loaded = List.copyOf(loader.get());
        if (generation.equals(this.generation)) points.put(key, loaded);
        return loaded;
    }

    /** live ingest 原地替换某股因子后调用（旧调用兼容）。 */
    public synchronized void invalidate(long ingestId, String code, Market market) {
        points.remove(key(String.valueOf(ingestId), code, market));
    }

    /** 带 revision 的定向失效。 */
    public synchronized void invalidate(long ingestId, long revision, String code, Market market) {
        points.remove(key(ingestId + ":" + revision, code, market));
    }

    /** 当前缓存条目数（测试/诊断用）。 */
    public synchronized int size() {
        return points.size();
    }

    private static String key(String generation, String code, Market market) {
        return generation + "|" + market.name() + "|" + code;
    }
}
