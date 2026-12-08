package com.jujin.agent.local.market.collect;

import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.market.port.ValuationWritePort;
import com.jujin.agent.storage.port.ValuationPort;

import com.jujin.agent.local.market.index.StockInfoIndex;


import com.jujin.agent.local.market.collect.ValuationCache;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * 全市场估值历史采集（东财日频 PE/PB/PS/PCF）。
 *
 * <p>日频数据，与两融同节奏：每日 collect 里增量补当日一行，首次由回填
 * 阶段拉近 30 日（分位因子需要长历史，长历史靠日积月累——这也是该数据
 * 越早开始采越好的原因）。
 */
public final class ValuationCollector {

    private static final Logger LOG = LoggerFactory.getLogger(ValuationCollector.class);

    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final ValuationClient client;
    private final StockInfoIndex stockInfoIndex;
    private final ValuationPort valuationReader;
    private final ValuationWritePort valuationWriter;

    /** 兼容旧构造：同一个 ValuationCache 同时承担读写。 */
    public ValuationCollector(ValuationClient client, StockInfoIndex stockInfoIndex,
                              ValuationCache cache) {
        this(client, stockInfoIndex, cache, cache);
    }

    @Inject
    public ValuationCollector(ValuationClient client, StockInfoIndex stockInfoIndex,
                              ValuationPort valuationReader,
                              ValuationWritePort valuationWriter) {
        this.client = client;
        this.stockInfoIndex = stockInfoIndex;
        this.valuationReader = valuationReader;
        this.valuationWriter = valuationWriter;
    }

    /** 采单只股票的新增估值。返回写入行数。 */
    public int collect(String code) {
        try {
            var last = valuationReader.latestDate(code);
            // 首次全量取上游单页最大深度（≈2 年）建立分位基线，之后只补增量
            var rows = last.isEmpty()
                ? client.fetchDeep(code)
                : client.fetchSince(code, last.get());
            if (rows.isEmpty()) return 0;
            valuationWriter.append(code, rows);
            return rows.size();
        } catch (Exception e) {
            LOG.debug("valuation collect failed for {}: {}", code, e.getMessage());
            return -1;
        }
    }

    /** 全市场增量采集。 */
    public int collectAllIfStale() {
        stockInfoIndex.ensureLoaded();
        return collect(stockInfoIndex.allCnCodes());
    }

    /** 指定股票集合的增量采集（回填/测试用）。 */
    public int collect(List<String> codes) {
        if (codes == null || codes.isEmpty()) return 0;
        LOG.info("ValuationCollector: {} stocks", codes.size());
        int rows = 0, errors = 0;
        for (String code : codes) {
            int n = collect(code);
            if (n < 0) {
                errors++;
                if (errors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("ValuationCollector: {} consecutive failures, aborting", errors);
                    break;
                }
            } else {
                rows += n;
                errors = 0;
            }
            sleep();
        }
        LOG.info("ValuationCollector done: {} rows for {} stocks", rows, codes.size());
        return rows;
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
