package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.KLineBar;

import com.jujin.agent.storage.Market;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.market.client.SinaAdjFactorClient;

import com.jujin.agent.market.client.EastMoneyDividendClient;

import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.AdjFactorPort;
import com.jujin.agent.storage.port.AdjFactorWritePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorPoint;

/**
 * 复权因子重推 — 用 {@link AdjFactorBuilder}（东财事件全集 × 新浪幅度）重算全市场
 * 因子并写回 {@link AdjFactorStore}。
 *
 * <h3>背景</h3>
 * 因子此前只由东财分红记录推导（{@code AdjFactorStore.buildFromDividends}）。
 * 双源对账发现个别事件的派息金额上游互相矛盾（宁德时代 2024-04-30：东财
 * 记录 10派20.11元 vs 新浪/腾讯口径 10派30.17元，两家前复权序列隐含倍率差
 * 1.5%）。本服务把新浪 qfq.js 的区间倍率升为权威，东财记录退为事件补集。
 *
 * <h3>失败语义（2026-10-16 修复"静默无效"）</h3>
 * 幅度源（新浪）不可用时<b>绝不退化成纯东财口径静默写盘</b>：
 * <ul>
 *   <li>新浪响应异常 → {@code SinaAdjFactorClient} 抛 IOException → 本股记 failed(-1)；</li>
 *   <li>新浪解析成功但无数据、而东财有分红记录 → 记 skipped(3)，保持磁盘原状；</li>
 *   <li>整批结束 changed==0 时输出 WARN（"0 变化"必须被看见，而不是当成成功）。</li>
 * </ul>
 * 旧实现在以上两种情况下都会把合并结果退化成纯东财口径，与磁盘内容一致 →
 * 既不写盘也不计异常，全市场跑完可以是"0 异常 0 变化"（口径升级实际未生效）。
 *
 * <h3>影响面</h3>
 * 因子变化 → 前复权 K 线变化 → 已预计算的因子（动量/形态等）随之变化。
 * 因此重推后必须重跑一次全市场因子预计算，且历史回测数字会变（不可与
 * 重推前的回测直接对比，见 AGENTS.md「跨数据口径不可比」）。
 */
public final class AdjFactorRebuildService {

    private static final Logger LOG = LoggerFactory.getLogger(AdjFactorRebuildService.class);

    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;
    /** 退化（skipped+fallback）占比超过该比例时按"幅度源整体不可用"报警。 */
    private static final double DEGRADED_ALERT_RATIO = 0.2;

    private final AdjFactorPort adjFactorReader;
    private final AdjFactorWritePort adjFactorWriter;
    private final KlineReadPort klineStore;
    private final EastMoneyDividendClient dividendClient;
    private final SinaAdjFactorClient sinaClient;
    private final StockInfoIndex stockInfoIndex;

    /**
     * 重推统计。
     *
     * @param scanned  扫描股票数
     * @param changed  因子已更新（口径真的变了）
     * @param unchanged 合并结果与磁盘一致
     * @param noData   两源都无事件（新上市/无送转）
     * @param skipped  幅度源无数据、东财有分红 → 保持原状（不写盘）
     * @param fallback 合并序列不健全 → 退回东财口径（保持原状，不写盘）
     * @param failed   拉取/解析失败
     */
    public record Stats(int scanned, int changed, int unchanged, int noData, int skipped,
                        int fallback, int failed) {
        /** 是否整批没有产生任何口径变化（对全市场重推而言通常是异常信号）。 */
        public boolean noChange() { return changed == 0; }

        @Override public String toString() {
            return "scanned=" + scanned + " changed=" + changed + " unchanged=" + unchanged
                + " noData=" + noData + " skipped=" + skipped + " fallback=" + fallback
                + " failed=" + failed;
        }
    }

    /** 兼容旧构造：同一个 AdjFactorStore 同时承担读写。 */
    public AdjFactorRebuildService(AdjFactorStore adjFactorStore,
                                   KlineStore klineStore,
                                   EastMoneyDividendClient dividendClient,
                                   SinaAdjFactorClient sinaClient,
                                   StockInfoIndex stockInfoIndex) {
        this(adjFactorStore, adjFactorStore, klineStore, dividendClient, sinaClient, stockInfoIndex);
    }

    @Inject
    public AdjFactorRebuildService(AdjFactorPort adjFactorReader, AdjFactorWritePort adjFactorWriter,
                                   KlineReadPort klineStore,
                                   EastMoneyDividendClient dividendClient,
                                   SinaAdjFactorClient sinaClient,
                                   StockInfoIndex stockInfoIndex) {
        this.adjFactorReader = adjFactorReader;
        this.adjFactorWriter = adjFactorWriter;
        this.klineStore = klineStore;
        this.dividendClient = dividendClient;
        this.sinaClient = sinaClient;
        this.stockInfoIndex = stockInfoIndex;
    }

    /** 全市场重推。 */
    public Stats rebuildAll() {
        stockInfoIndex.ensureLoaded();
        return rebuild(stockInfoIndex.allCnCodes());
    }

    /** 指定股票集合重推。 */
    public Stats rebuild(List<String> codes) {
        var scanned = new AtomicInteger();
        var changed = new AtomicInteger();
        var unchanged = new AtomicInteger();
        var noData = new AtomicInteger();
        var skipped = new AtomicInteger();
        var fallback = new AtomicInteger();
        var failed = new AtomicInteger();
        var consecutive = 0;

        LOG.info("AdjFactorRebuild: {} stocks", codes.size());
        for (String code : codes) {
            int r = rebuildOne(code);
            scanned.incrementAndGet();
            switch (r) {
                case 2 -> changed.incrementAndGet();
                case 1 -> unchanged.incrementAndGet();
                case 0 -> noData.incrementAndGet();
                case 3 -> skipped.incrementAndGet();
                case 4 -> fallback.incrementAndGet();
                default -> failed.incrementAndGet();
            }
            if (r < 0) {
                consecutive++;
                if (consecutive >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("AdjFactorRebuild: {} consecutive failures, aborting", consecutive);
                    break;
                }
            } else {
                consecutive = 0;
            }
            sleep();
        }
        var stats = new Stats(scanned.get(), changed.get(), unchanged.get(), noData.get(),
            skipped.get(), fallback.get(), failed.get());
        LOG.info("AdjFactorRebuild done: {}", stats);
        // 退化率聚合告警：幅度源整体不可用时，逐股告警会淹没在几千行里，且"changed>0"
        // 时 noChange() 分支不会触发 —— 用比例兜住"全局降级但偶有成功"的中间态。
        int degraded = stats.skipped() + stats.fallback();
        if (stats.scanned() > 0 && degraded > stats.scanned() * DEGRADED_ALERT_RATIO) {
            LOG.error("AdjFactorRebuild: 退化率异常 {}/{} ({}%) — 幅度源疑似整体不可用"
                + "（skipped=幅度源无数据, fallback=闸门拦下），本次口径基本未升级",
                degraded, stats.scanned(), degraded * 100 / stats.scanned());
        }
        // "0 变化"必须被看见：口径升级未落盘时旧实现只打印一行 done，外部无法区分
        // "合并生效且磁盘已是最新" 与 "幅度源整体不可用、静默退化为纯东财口径"。
        if (stats.noChange()) {
            if (stats.failed() > 0 || stats.skipped() > 0 || stats.fallback() > 0) {
                LOG.warn("AdjFactorRebuild: changed=0 且 failed={} skipped={} fallback={} — "
                    + "幅度源可能整体不可用或合并整体被闸门拦下，复权口径未升级（详见上方逐股告警）",
                    stats.failed(), stats.skipped(), stats.fallback());
            } else {
                LOG.warn("AdjFactorRebuild: changed=0（{} 只比对全部一致）— 若本次本应升级口径，"
                    + "请确认磁盘内容与合并口径一致（sampled verify）", stats.unchanged());
            }
        }
        return stats;
    }

    /**
     * 重推单只股票。
     *
     * @return 2=因子已更新，1=无变化，0=两源都无事件（无因子），
     *         3=幅度源无数据而东财有分红（保持原状，不写盘），
     *         4=合并序列不健全→退回东财口径（保持原状，不写盘），-1=拉取/解析失败
     */
    public int rebuildOne(String code) {
        try {
            var bars = klineStore.queryRaw(code, Market.CN, KlinePeriod.DAILY,
                LocalDate.of(2015, 1, 1), MarketTime.today());
            var divs = dividendClient.fetchDividends(code);
            // 幅度源用新浪（qfq.js 的累计因子干净）；腾讯 qfq 对长年上涨股的老数据
            // 是负值/减常数形态（实测茅台 2016 qfq = day-297.75），比值法不可用。
            // 解析失败/拦截页会抛 IOException（不会静默返回空）→ 本股走 -1。
            List<FactorPoint> magnitude = sinaClient.fetchCn(code).stream()
                .map(p -> new FactorPoint(p.date(), p.factor()))
                .toList();
            if ((divs == null || divs.isEmpty()) && magnitude.isEmpty()) {
                return 0;   // 两源都无事件 — 保持原状（通常是新上市/无送转）
            }
            // 东财有分红、幅度源却没有 → 合并缺一半依据。绝不能退化成纯东财口径
            // 写盘（那正是"重推成功但磁盘未变"的成因），保持原状并计入 skipped。
            if (magnitude.isEmpty()) {
                LOG.warn("[adj-rebuild] {} 东财有 {} 条分红但幅度源无数据 → 保持原状（不写盘）",
                    code, divs.size());
                return 3;
            }
            var built = AdjFactorBuilder.buildDetailed(
                divs != null ? divs : List.of(),
                bars != null ? bars : List.<KLineBar>of(),
                magnitude);
            // 闸门拦下 → 保持磁盘原状，不写盘（静默退回旧口径 = 外部无法察觉的降级）
            if (!built.mergedTrusted()) {
                LOG.warn("[adj-rebuild] {} {} → 保持原状（不写盘）", code, built.note());
                return 4;
            }
            var merged = built.points();
            if (merged.isEmpty()) return 0;

            var current = adjFactorReader.points(code);
            if (AdjFactorWritePort.samePoints(current, merged)) return 1;

            adjFactorWriter.save(code, Market.CN, merged);
            LOG.info("[adj-rebuild] {} 因子更新: {} → {} 个变化点", code, current.size(), merged.size());
            return 2;
        } catch (Exception e) {
            LOG.warn("AdjFactorRebuild failed for {}: {}", code, e.getMessage());
            return -1;
        }
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
