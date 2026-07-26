package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.CollectInput;
import com.jujin.agent.analyst.contract.CollectOutput;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * {@code core:collect} DAG 节点 — 数据采集。
 *
 * <p>收集诊断所需全部初始数据：K线、StockIdentity、StockInfo、实时估值、技术指标。
 * 注册方式（{@code AnalyseGraph.registerMarkers()}）：
 * <pre>{code}
 * idx.register(dataAssembler::accept, Set.of("core:collect"));
 * </pre>
 */
public final class DataAssembler {

    private static final Logger LOG = LoggerFactory.getLogger(DataAssembler.class);

    private final DataService dataService;
    private final KlineStore klineRepo;
    private final LocalDataStore store;

    @Inject
    public DataAssembler(DataService dataService, KlineStore klineRepo,
                          LocalDataStore store) {
        this.dataService = dataService;
        this.klineRepo = klineRepo;
        this.store = store;
    }

    /** 执行数据采集。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new CollectInput(ctx);
        long t0 = System.currentTimeMillis();

        String code = input.code();
        Market market = input.market();
        LOG.info("Data collection starting for {}@{}", code, market);
        try {
            LocalDate btDate = ctx.getAs(KEY.BACKTEST_DATE);

            var identity = dataService.resolveIdentity(code, market);
            String name = identity.name();

            if (store != null) {
                CollectOutput.putSession(ctx, store.newSession(code, market, btDate), store);
            }

            var bars = btDate != null
                ? klineRepo.query(code, market, btDate.minusDays(250), btDate)
                : dataService.getKLine(identity);
            CollectOutput.putBars(ctx, name, identity, dataService.getStockInfo(identity), bars);

            if (btDate == null) {
                try {
                    var quote = dataService.getQuote(identity);
                    if (quote != null) {
                        CollectOutput.putQuote(ctx,
                            quote.pe() != null ? quote.pe().toString() : null,
                            quote.peTtm() != null ? quote.peTtm().toString() : null,
                            quote.pb() != null ? quote.pb().toString() : null);
                    }
                } catch (Exception e) {
                    LOG.debug("Quote PE/PB fetch failed: {}", e.getMessage());
                }
            }

            CollectOutput.putIndicators(ctx, bars);
            CollectOutput.putSummary(ctx, name, bars.size());
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Data collection done for {}@{} (K-line: {} bars, {} ms)", code, market,
                bars.size(), elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Data collection failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            CollectOutput.commitError(ctx, e.getMessage());
            ctx.stop();
        }
    }
}
