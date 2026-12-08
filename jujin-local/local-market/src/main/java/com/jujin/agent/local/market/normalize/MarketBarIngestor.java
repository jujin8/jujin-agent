package com.jujin.agent.local.market.normalize;

import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.KlineWritePort;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * **唯一写库入口** —— 所有适配器的 K 线落库都经过这里。
 *
 * <p>职责：
 * <ol>
 *   <li>只允许本版承诺的市场：**CN**（HK/US 读取能力保留，写库暂停）；</li>
 *   <li>源必须声明 {@code writeBackMarkets} 覆盖目标市场（未声明 = 不写库）；</li>
 *   <li>交给 {@link BarNormalizer} 归一化/校验（RAW、手、万元、币种、OHLC 合法性、去重）；</li>
 *   <li>统一调用 {@link KlineWritePort#upsert}。</li>
 * </ol>
 *
 * <p>适配器不再各自 {@code klineStore.upsert}；主源选择在台账/描述符，不写
 * "if 腾讯 / if TickFlow" 的代码特例。
 */
public final class MarketBarIngestor {

    private static final Logger LOG = LoggerFactory.getLogger(MarketBarIngestor.class);

    private final KlineWritePort store;

    /** 兼容旧测试/调用方的具体类型构造；生产只依赖端口。 */
    public MarketBarIngestor(KlineStore store) {
        this((KlineWritePort) store);
    }

    @Inject
    public MarketBarIngestor(KlineWritePort store) {
        this.store = store;
    }

    /**
     * 归一化并写入。
     *
     * @return KlineStore 合并后该 (code, period) 的总条数
     * @throws IllegalArgumentException 拒绝写库（市场/声明/数据非法）
     */
    public int ingest(SourceDescriptor descriptor, String code, Market market, KlinePeriod period,
                      List<? extends KLineBar> bars, String source, Instant fetchedAt,
                      LocalDate dataAsOf) {
        if (market != Market.CN) {
            throw new IllegalArgumentException("本版 K 线写库只允许 CN（收到 " + market + "）");
        }
        if (descriptor == null || !descriptor.writeBackMarkets().contains(market)) {
            throw new IllegalArgumentException("源未声明写库市场 " + market + "，拒绝写库");
        }
        var canonical = BarNormalizer.normalize(descriptor, code, market, period, bars,
            source, fetchedAt, dataAsOf);
        if (canonical.isEmpty()) return 0;
        int total = store.upsert(canonical, code, market, period);
        LOG.debug("K 线写入 {} {} {}：本批 {} 根（归一化后），库里共 {} 根",
            code, market, period, canonical.size(), total);
        return total;
    }

    /**
     * 指数 K 线写入：与个股同一套归一化，但落到 {@link KlineWritePort#upsertIndex}（is_index=1）。
     */
    public int ingestIndex(SourceDescriptor descriptor, String code, Market market,
                           KlinePeriod period, List<? extends KLineBar> bars, String source,
                           Instant fetchedAt, LocalDate dataAsOf) {
        if (market != Market.CN) {
            throw new IllegalArgumentException("本版 K 线写库只允许 CN（收到 " + market + "）");
        }
        if (descriptor == null || !descriptor.writeBackMarkets().contains(market)) {
            throw new IllegalArgumentException("源未声明写库市场 " + market + "，拒绝写库");
        }
        var canonical = BarNormalizer.normalize(descriptor, code, market, period, bars,
            source, fetchedAt, dataAsOf);
        if (canonical.isEmpty()) return 0;
        int total = store.upsertIndex(canonical, code, market, period);
        LOG.debug("指数 K 线写入 {} {} {}：本批 {} 根，库里共 {} 根",
            code, market, period, canonical.size(), total);
        return total;
    }

    /**
     * 派生数据写入（周/月线聚合）：输入已标准化为 手/万元，只做校验/去重后落库，
     * **不会**再次 ÷100/÷10000。来源与口径仍显式记录。
     */
    public int ingestDerived(String source, String code, Market market, KlinePeriod period,
                             List<? extends KLineBar> bars, Instant fetchedAt, LocalDate dataAsOf) {
        if (market != Market.CN) {
            throw new IllegalArgumentException("本版 K 线写库只允许 CN（收到 " + market + "）");
        }
        var canonical = BarNormalizer.normalizeDerived(code, market, period, bars,
            source, fetchedAt, dataAsOf);
        if (canonical.isEmpty()) return 0;
        int total = store.upsert(canonical, code, market, period);
        LOG.debug("派生 K 线写入 {} {} {}（{}）：本批 {} 根，库里共 {} 根",
            code, market, period, source, canonical.size(), total);
        return total;
    }
}
