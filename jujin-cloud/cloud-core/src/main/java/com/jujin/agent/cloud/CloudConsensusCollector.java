package com.jujin.agent.cloud;

import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.ConsensusWritePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/**
 * Cloud 一致预期采集：东财 F10 盈利预测，按股票写入 PostgreSQL。
 *
 * <p>周频数据，只在 {@code consensusStale(days)} 时补采；写入失败不阻断其它股票。
 */
public final class CloudConsensusCollector {

    private static final Logger LOG = LoggerFactory.getLogger(CloudConsensusCollector.class);
    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final SignalDataClient client;
    private final StockCatalogPort catalog;
    private final ConsensusPort reader;
    private final ConsensusWritePort writer;

    @Inject
    public CloudConsensusCollector(SignalDataClient client, StockCatalogPort catalog,
                                   ConsensusPort reader, ConsensusWritePort writer) {
        this.client = client;
        this.catalog = catalog;
        this.reader = reader;
        this.writer = writer;
    }

    /** 采集 stale 股票的一致预期；返回成功写入的股票数。 */
    public int collectStale(int staleDays) {
        var codes = catalog.allCnCodes();
        int collected = 0;
        int errors = 0;
        int consecutive = 0;
        var cutoff = LocalDate.now().minusDays(Math.max(0, staleDays));
        for (String code : codes) {
            try {
                if (staleDays > 0) {
                    var last = reader.latestDate(code);
                    if (last.isPresent() && !last.get().isBefore(cutoff)) continue;
                }
                var rows = client.fetchConsensus(code);
                if (rows.isEmpty()) continue;
                writer.append(code, LocalDate.now(), rows.stream()
                    .map(e -> new ConsensusRecord(e.fiscalYear(), e.analystCount(),
                        e.epsAvg() == null ? null : e.epsAvg().doubleValue(),
                        e.forwardPE() == null ? null : e.forwardPE().doubleValue(),
                        e.peg() == null ? null : e.peg().doubleValue()))
                    .toList());
                collected++;
                consecutive = 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                errors++;
                consecutive++;
                LOG.debug("[cloud] 一致预期 {} 失败: {}", code, e.getMessage());
                if (consecutive >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.warn("[cloud] 一致预期连续 {} 次失败，提前结束", consecutive);
                    break;
                }
            }
            sleep();
        }
        LOG.info("[cloud] 一致预期 codes={} collected={} errors={}",
            codes.size(), collected, errors);
        return collected;
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
