package com.jujin.agent.market.collect;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.ConsensusWritePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * 全市场一致预期采集（engine 共享实现）。
 *
 * <p>只依赖 {@link StockCatalogPort} 与一致预期读写端口；local/cloud 各自绑定
 * SQLite/PostgreSQL 实现，不再维护两份采集/解析逻辑。
 */
public final class ConsensusCollector {

    private static final Logger LOG = LoggerFactory.getLogger(ConsensusCollector.class);
    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final SignalDataClient client;
    private final StockCatalogPort catalog;
    private final ConsensusPort reader;
    private final ConsensusWritePort writer;

    @Inject
    public ConsensusCollector(SignalDataClient client, StockCatalogPort catalog,
                              ConsensusPort reader, ConsensusWritePort writer) {
        this.client = client;
        this.catalog = catalog;
        this.reader = reader;
        this.writer = writer;
    }

    /** 采单只股票的一致预期快照（当天日期落盘）；幂等。 */
    public boolean collect(String code) {
        try {
            var eps = client.fetchConsensus(code);
            if (eps.isEmpty()) return false;
            writer.append(code, MarketTime.today(), eps.stream()
                .map(e -> new ConsensusRecord(
                    e.fiscalYear(), e.analystCount(),
                    e.epsAvg() == null ? null : e.epsAvg().doubleValue(),
                    e.forwardPE() == null ? null : e.forwardPE().doubleValue(),
                    e.peg() == null ? null : e.peg().doubleValue()))
                .toList());
            return true;
        } catch (Exception e) {
            LOG.debug("[consensus] {} 采集失败: {}", code, e.getMessage());
            return false;
        }
    }

    /** 全市场 stale 采集；返回成功写入的股票数。 */
    public int collectStale(int staleDays) {
        catalog.ensureLoaded();
        return collect(catalog.allCnCodes(), staleDays);
    }

    /** 指定股票集合的 stale 采集（回填/测试用）。 */
    public int collect(List<String> codes, int staleDays) {
        if (codes == null || codes.isEmpty()) return 0;
        int collected = 0;
        int consecutiveErrors = 0;
        int skipped = 0;
        var cutoff = MarketTime.today().minusDays(Math.max(0, staleDays));
        for (String code : codes) {
            if (staleDays > 0) {
                var last = reader.latestDate(code);
                if (last.isPresent() && !last.get().isBefore(cutoff)) {
                    skipped++;
                    continue;
                }
            }
            if (collect(code)) {
                collected++;
                consecutiveErrors = 0;
            } else {
                consecutiveErrors++;
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.warn("[consensus] 连续 {} 次失败，提前结束", consecutiveErrors);
                    break;
                }
            }
            sleep();
        }
        LOG.info("[consensus] codes={} collected={} skipped={}", codes.size(), collected, skipped);
        return collected;
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
