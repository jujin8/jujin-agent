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
 * 复权因子重推 — 用 {@link AdjFactorBuilder}（东财事件 × 腾讯幅度）重算全市场
 * 因子并写回 {@link AdjFactorStore}。
 *
 * <h3>背景</h3>
 * 因子此前只由东财分红记录推导（{@code AdjFactorStore.buildFromDividends}）。
 * 双源对账发现个别事件的派息金额上游互相矛盾（宁德时代 2024-04-30：东财
 * 记录 10派20.11元 vs 腾讯元数据 10派30.17元，两家前复权序列隐含倍率差
 * 1.5%）。本服务把腾讯检测到的事件幅度升为权威，东财记录退为事件补集。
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
    private final TencentFqKLineClient tencentClient;
    private final StockInfoIndex stockInfoIndex;

    /** 重推统计。 */
    public record Stats(int scanned, int changed, int unchanged, int noData, int failed) {}

    @Inject
    public AdjFactorRebuildService(AdjFactorStore adjFactorStore,
                                   KlineStore klineStore,
                                   EastMoneyDividendClient dividendClient,
                                   TencentFqKLineClient tencentClient,
                                   StockInfoIndex stockInfoIndex) {
        this.adjFactorStore = adjFactorStore;
        this.klineStore = klineStore;
        this.dividendClient = dividendClient;
        this.tencentClient = tencentClient;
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
        var stats = new Stats(scanned.get(), changed.get(), unchanged.get(), noData.get(), failed.get());
        LOG.info("AdjFactorRebuild done: {}", stats);
        return stats;
    }

    /**
     * 重推单只股票。
     *
     * @return 2=因子已更新，1=无变化，0=两源都无事件（无因子），-1=拉取失败
     */
    public int rebuildOne(String code) {
        try {
            var bars = klineStore.queryRaw(code, Market.CN, KlineStore.Period.DAILY,
                LocalDate.of(2015, 1, 1), LocalDate.now());
            var divs = dividendClient.fetchDividends(code);
            // 腾讯客户端的 FactorPoint 是另一类型 — 转成 AdjFactorStore 的
            var tencentRaw = tencentClient.fetchFactors(code, Market.CN,
                LocalDate.of(2015, 1, 1), LocalDate.now());
            List<AdjFactorStore.FactorPoint> tencent = tencentRaw == null ? List.of()
                : tencentRaw.stream()
                    .map(p -> new AdjFactorStore.FactorPoint(p.date(), p.factor()))
                    .toList();
            if ((divs == null || divs.isEmpty()) && (tencent == null || tencent.isEmpty())) {
                return 0;   // 两源都无事件 — 保持原状（通常是新上市/无送转）
            }
            var merged = AdjFactorBuilder.build(
                divs != null ? divs : List.of(),
                bars != null ? bars : List.<KLineBar>of(),
                tencent != null ? tencent : List.of());
            if (merged.isEmpty()) return 0;

            var current = adjFactorStore.points(code);
            if (samePoints(current, merged)) return 1;

            adjFactorStore.save(code, Market.CN, merged);
            LOG.info("[adj-rebuild] {} 因子更新: {} → {} 个变化点", code, current.size(), merged.size());
            return 2;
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
