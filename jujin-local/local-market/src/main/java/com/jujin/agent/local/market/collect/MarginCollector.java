package com.jujin.agent.local.market.collect;

import com.jujin.agent.market.client.MarginClient;
import com.jujin.agent.market.port.MarginWritePort;
import com.jujin.agent.storage.port.MarginPort;

import com.jujin.agent.local.market.index.StockInfoIndex;


import com.jujin.agent.local.market.collect.MarginCache;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * 全市场融资融券采集 — 增量落盘到 {@link MarginCache}。
 *
 * <p>两融是日频数据（每交易日盘后更新），且上游一次可返回近 60 个自然日，
 * 因此采集策略是"取本地最新日期之后的新行"，天然幂等：重复执行只会在
 * 无新数据时写零行。历史深度由首次全量回填（DataBackfillService 的
 * margin 阶段）建立，之后按日增量即可撑起时序因子。
 */
public final class MarginCollector {

    private static final Logger LOG = LoggerFactory.getLogger(MarginCollector.class);

    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final MarginClient client;
    private final StockInfoIndex stockInfoIndex;
    private final MarginPort marginReader;
    private final MarginWritePort marginWriter;

    /** 兼容旧构造：同一个 MarginCache 同时承担读写。 */
    public MarginCollector(MarginClient client, StockInfoIndex stockInfoIndex,
                           MarginCache cache) {
        this(client, stockInfoIndex, cache, cache);
    }

    @Inject
    public MarginCollector(MarginClient client, StockInfoIndex stockInfoIndex,
                           MarginPort marginReader, MarginWritePort marginWriter) {
        this.client = client;
        this.stockInfoIndex = stockInfoIndex;
        this.marginReader = marginReader;
        this.marginWriter = marginWriter;
    }

    /** 采单只股票的新增两融明细。返回写入行数（0=无新数据）。 */
    public int collect(String code) {
        try {
            LocalDate after = marginReader.latestDate(code)
                .orElse(LocalDate.of(2000, 1, 1));   // 无本地数据 → 首次全量
            var rows = client.fetchSince(code, after);
            if (rows.isEmpty()) return 0;
            marginWriter.append(code, rows);
            return rows.size();
        } catch (Exception e) {
            LOG.debug("margin collect failed for {}: {}", code, e.getMessage());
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
        LOG.info("MarginCollector: {} stocks", codes.size());
        int rows = 0, errors = 0;
        for (String code : codes) {
            int n = collect(code);
            if (n < 0) {
                errors++;
                if (errors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("MarginCollector: {} consecutive failures, aborting", errors);
                    break;
                }
            } else {
                rows += n;
                errors = 0;
            }
            sleep();
        }
        LOG.info("MarginCollector done: {} rows for {} stocks", rows, codes.size());
        return rows;
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
