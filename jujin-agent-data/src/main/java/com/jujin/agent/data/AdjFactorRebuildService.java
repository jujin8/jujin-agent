package com.jujin.agent.data;

import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 复权因子重推 — 用 {@link AdjFactorBuilder}（东财事件 × 新浪幅度）重算全市场
 * 因子并写回 {@link AdjFactorStore}。
 *
 * <h3>背景</h3>
 * 因子此前只由东财分红记录推导（{@code AdjFactorStore.buildFromDividends}）。
 * 双源对账发现个别事件的派息金额上游互相矛盾（宁德时代 2024-04-30：东财
 * 记录 10派20.11元 vs 上游元数据 10派30.17元，两家前复权序列隐含倍率差
 * 1.5%）。本服务把幅度源检测到的事件幅度升为权威，东财记录退为事件补集。
 *
 * <h3>唯一口径（2026-10-16）</h3>
 * 本服务是复权因子<b>唯一</b>的推导口径。此前实时采集
 * （{@code TencentFqKLineAdapter}）与回填（{@code DataBackfillService}）
 * 各自用纯东财公式覆盖写盘，会把合并口径静默回退——现已全部改为委托本服务。
 * 新增写入方前请先确认不会引入第二套口径。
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

    private final AdjFactorStore adjFactorStore;
    private final KlineStore klineStore;
    private final EastMoneyDividendClient dividendClient;
    private final SinaAdjFactorClient sinaClient;
    private final StockInfoIndex stockInfoIndex;

    /** 重推统计。degraded = 退化为单源口径的股票数（幅度源不可用或闸门拦截）。 */
    public record Stats(int scanned, int changed, int unchanged, int noData, int degraded, int failed) {}

    @Inject
    public AdjFactorRebuildService(AdjFactorStore adjFactorStore,
                                   KlineStore klineStore,
                                   EastMoneyDividendClient dividendClient,
                                   SinaAdjFactorClient sinaClient,
                                   StockInfoIndex stockInfoIndex) {
        this.adjFactorStore = adjFactorStore;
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
        var degraded = new AtomicInteger();
        var failed = new AtomicInteger();
        var consecutive = 0;

        LOG.info("AdjFactorRebuild: {} stocks", codes.size());
        for (String code : codes) {
            int r = rebuildOne(code);
            scanned.incrementAndGet();
            switch (r) {
                case 3 -> degraded.incrementAndGet();
                case 2 -> changed.incrementAndGet();
                case 1 -> unchanged.incrementAndGet();
                case 0 -> noData.incrementAndGet();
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
            degraded.get(), failed.get());
        LOG.info("AdjFactorRebuild done: {}", stats);
        // 退化（单源口径）必须可见：全市场重推最容易出的"假成功"就是幅度源不可用
        // 导致所有股票都退回旧东财口径——统计上 changed 可能是 0、failed 也是 0。
        if (stats.degraded() > 0) {
            double pct = 100.0 * stats.degraded() / Math.max(1, stats.scanned());
            LOG.warn("AdjFactorRebuild: {} 只({}%)退化为单源口径（幅度源不可用或闸门拦截）"
                + "——这些股票的复权因子仍是旧的纯东财口径", stats.degraded(), Math.round(pct));
            if (pct > 20) {
                LOG.error("AdjFactorRebuild: 幅度源整体不可用（退化率 {}%），本轮结果不可信；"
                    + "请确认新浪可用后重跑，勿据此重跑因子预计算", Math.round(pct));
            }
        }
        return stats;
    }

    /**
     * 重推单只股票。
     *
     * @return 3=已更新/无变化但退化为单源口径，2=因子已更新，1=无变化，
     *         0=两源都无事件（无因子），-1=拉取失败
     */
    public int rebuildOne(String code) {
        try {
            var bars = klineStore.queryRaw(code, Market.CN, KlineStore.Period.DAILY,
                LocalDate.of(2015, 1, 1), LocalDate.now());
            var divs = dividendClient.fetchDividends(code);
            // 幅度源用新浪（qfq.js 的累计因子干净）；腾讯 qfq 对长年上涨股的老数据
            // 是负值/减常数形态（实测茅台 2016 qfq = day-297.75），比值法不可用。
            List<AdjFactorStore.FactorPoint> magnitude = sinaClient.fetchCn(code).stream()
                .map(p -> new AdjFactorStore.FactorPoint(p.date(), p.factor()))
                .toList();
            if ((divs == null || divs.isEmpty()) && magnitude.isEmpty()) {
                return 0;   // 两源都无事件 — 保持原状（通常是新上市/无送转）
            }
            var result = AdjFactorBuilder.buildDetailed(
                divs != null ? divs : List.of(),
                bars != null ? bars : List.<KLineBar>of(),
                magnitude);
            var merged = result.points();
            if (merged.isEmpty()) return 0;

            var current = adjFactorStore.points(code);
            boolean same = samePoints(current, merged);
            if (!same) {
                adjFactorStore.save(code, Market.CN, merged);
                LOG.info("[adj-rebuild] {} 因子更新: {} → {} 个变化点", code, current.size(), merged.size());
            }
            if (result.fallback()) {
                // 单源口径：结果等于旧东财推导，口径没升级。单独计数，绝不谎报成功。
                LOG.warn("[adj-rebuild] {} 退化为单源口径: {}", code, result.fallbackReason());
                return 3;
            }
            return same ? 1 : 2;
        } catch (Exception e) {
            LOG.debug("AdjFactorRebuild failed for {}: {}", code, e.getMessage());
            return -1;
        }
    }

    /** 变化点序列逐点比对（日期必须一致，倍率差 >0.1% 视为不同）。 */
    private static boolean samePoints(List<AdjFactorStore.FactorPoint> a,
                                      List<AdjFactorStore.FactorPoint> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).date().equals(b.get(i).date())) return false;
            double x = a.get(i).factor(), y = b.get(i).factor();
            if (Math.abs(x / y - 1.0) > 0.001) return false;
        }
        return true;
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
