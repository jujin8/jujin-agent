package com.jujin.agent.assess.node;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.contract.CollectInput;
import com.jujin.agent.assess.contract.CollectOutput;
import com.jujin.agent.storage.*;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.port.MarketDataGateway;
import com.jujin.agent.storage.StockIdentity;

/**
 * {@code core:collect} DAG 节点 — 数据采集。
 *
 * <p>收集诊断所需全部初始数据：K线、StockIdentity、StockInfo、实时估值、技术指标。
 */
public final class DataAssembler {

    private static final Logger LOG = LoggerFactory.getLogger(DataAssembler.class);

    private final MarketDataGateway dataService;
    private final KlineReadPort klineRepo;
    private final TopicDataResolver store;

    /** 实时估值当日缓存（PE/PB 当日不变，避免每次诊断重复拉取腾讯行情）。 */
    private final Map<String, GlobalQuote> quoteCache = new ConcurrentHashMap<>();
    private volatile LocalDate quoteCacheDate = LocalDate.MIN;

    @Inject
    public DataAssembler(MarketDataGateway dataService, KlineReadPort klineRepo,
                          TopicDataResolver store) {
        this.dataService = dataService;
        this.klineRepo = klineRepo;
        this.store = store;
    }

    /** 当日缓存拉取实时估值；跨日自动失效。 */
    private GlobalQuote getQuoteCached(StockIdentity identity) {
        LocalDate today = MarketTime.today();
        if (!today.equals(quoteCacheDate)) {
            quoteCache.clear();
            quoteCacheDate = today;
        }
        String key = identity.market() + ":" + identity.code();
        return quoteCache.computeIfAbsent(key, k -> dataService.getQuote(identity));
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
            // asOf 前视防护：回放模式只注入稳定参考数据（交易所/板块/地区），
            // 省略行业/概念——它们是"今天"的快照，没有历史序列。
            var info = btDate != null
                ? dataService.getStockInfoStable(identity)
                : dataService.getStockInfo(identity);
            CollectOutput.putBars(ctx, name, identity, info, bars);

            if (btDate == null) {
                try {
                    var quote = getQuoteCached(identity);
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
