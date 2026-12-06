package com.jujin.agent.cloud;

import com.jujin.agent.market.client.MarginClient;
import com.jujin.agent.market.client.MarginWritePort;
import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.market.client.ValuationWritePort;
import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.market.service.RouteProfile;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Cloud 盘后采集：指数、全市场 K 线、两融、估值。
 *
 * <p>与 local 的 {@code MarketCollectionTasks} 同一组步骤语义，但数据落到 PostgreSQL。
 * 板块快照与一致预期在 cloud 还没有采集实现：返回 0 并记录日志，不伪造成功；
 * 漂移重采由周任务全量重采兜底。
 */
public final class CloudMarketCollection implements MarketCollectionPort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudMarketCollection.class);
    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final CloudDataRefresh refresh;
    private final StockCatalogPort catalog;
    private final MarginClient marginClient;
    private final ValuationClient valuationClient;
    private final MarginPort marginReader;
    private final MarginWritePort marginWriter;
    private final ValuationPort valuationReader;
    private final ValuationWritePort valuationWriter;

    @Inject
    public CloudMarketCollection(CloudDataRefresh refresh, StockCatalogPort catalog,
                                 MarginClient marginClient, ValuationClient valuationClient,
                                 MarginPort marginReader, MarginWritePort marginWriter,
                                 ValuationPort valuationReader,
                                 ValuationWritePort valuationWriter) {
        this.refresh = refresh;
        this.catalog = catalog;
        this.marginClient = marginClient;
        this.valuationClient = valuationClient;
        this.marginReader = marginReader;
        this.marginWriter = marginWriter;
        this.valuationReader = valuationReader;
        this.valuationWriter = valuationWriter;
    }

    @Override public int indexes() {
        return refresh.refreshIndexes();
    }

    @Override public int staleKlines() {
        var result = refresh.refreshAllIfStale(1, RouteProfile.QUALITY, Set.of());
        if (result.failed() > 0) {
            LOG.warn("[cloud-collect] 行情刷新 failed={} total={}", result.failed(), result.total());
        }
        return result.bars();
    }

    @Override public int driftedRecollect() {
        // 前复权漂移检测依赖本地全量 K 线扫描；cloud 先用周任务 fullRecollect 兜底。
        LOG.info("[cloud-collect] driftedRecollect 暂无 cloud 实现，跳过；weekly-collect 全量重采兜底");
        return 0;
    }

    @Override public int fullRecollect() {
        var result = refresh.refreshAll(RouteProfile.QUALITY, Set.of());
        if (result.failed() > 0) {
            LOG.warn("[cloud-collect] 全量行情刷新 failed={} total={}",
                result.failed(), result.total());
        }
        return result.bars();
    }

    @Override public int consensusStale(int days) {
        LOG.info("[cloud-collect] 一致预期采集暂无 cloud 实现，跳过（days={}）", days);
        return 0;
    }

    @Override public int sectors() {
        LOG.info("[cloud-collect] 板块快照采集暂无 cloud 实现，跳过");
        return 0;
    }

    @Override public int margin() {
        return collectMargins(catalog.allCnCodes());
    }

    @Override public int valuation() {
        return collectValuations(catalog.allCnCodes());
    }

    private int collectMargins(List<String> codes) {
        int rows = 0, errors = 0, consecutive = 0;
        for (String code : codes) {
            try {
                var after = marginReader.latestDate(code)
                    .orElse(LocalDate.of(2000, 1, 1));
                var data = marginClient.fetchSince(code, after);
                if (!data.isEmpty()) {
                    marginWriter.append(code, data);
                    rows += data.size();
                }
                consecutive = 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                errors++;
                consecutive++;
                LOG.debug("[cloud-collect] margin {} 失败: {}", code, e.getMessage());
                if (consecutive >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.warn("[cloud-collect] margin 连续 {} 次失败，提前结束", consecutive);
                    break;
                }
            }
            sleep();
        }
        if (!codes.isEmpty() && errors == codes.size()) {
            LOG.warn("[cloud-collect] margin 全部失败，可能是东财接口不可达");
        }
        LOG.info("[cloud-collect] margin codes={} rows={} errors={}", codes.size(), rows, errors);
        return rows;
    }

    private int collectValuations(List<String> codes) {
        int rows = 0, errors = 0, consecutive = 0;
        for (String code : codes) {
            try {
                var last = valuationReader.latestDate(code);
                // 首次只取近 30 日：历史深度由导入/显式回填负责，避免日任务对 5000 只股票翻页。
                var data = last.isEmpty()
                    ? valuationClient.fetch(code, 30)
                    : valuationClient.fetchSince(code, last.get());
                if (!data.isEmpty()) {
                    valuationWriter.append(code, data);
                    rows += data.size();
                }
                consecutive = 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                errors++;
                consecutive++;
                LOG.debug("[cloud-collect] valuation {} 失败: {}", code, e.getMessage());
                if (consecutive >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.warn("[cloud-collect] valuation 连续 {} 次失败，提前结束", consecutive);
                    break;
                }
            }
            sleep();
        }
        if (!codes.isEmpty() && errors == codes.size()) {
            LOG.warn("[cloud-collect] valuation 全部失败，可能是东财接口不可达");
        }
        LOG.info("[cloud-collect] valuation codes={} rows={} errors={}", codes.size(), rows, errors);
        return rows;
    }

    private static void sleep() {
        try {
            Thread.sleep(API_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
