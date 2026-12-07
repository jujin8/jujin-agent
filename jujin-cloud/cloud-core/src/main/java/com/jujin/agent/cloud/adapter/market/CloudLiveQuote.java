package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloud 报价：盘中优先用腾讯实时行情，失败/休市时回退到 active bars 的收盘快照。
 *
 * <p>watch 的盘中价格预警依赖这条链路；但实时源不能改变“历史/估值”读取，
 * 因此只替换 {@link LatestQuotePort}，K 线、复权和快照仍走 PostgreSQL。
 */
public final class CloudLiveQuote implements LatestQuotePort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudLiveQuote.class);

    private final TencentQuoteClient tencent;
    private final CloudLatestQuote fallback;

    @Inject
    public CloudLiveQuote(TencentQuoteClient tencent, CloudLatestQuote fallback) {
        this.tencent = tencent;
        this.fallback = fallback;
    }

    @Override
    public GlobalQuote latest(StockIdentity stock) throws IOException, InterruptedException {
        try {
            var quote = tencent.fetchOne(stock);
            if (usable(quote)) return quote;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            LOG.debug("[cloud] 实时报价 {} 不可用，回退收盘快照: {}", stock.code(), e.getMessage());
        }
        return fallback.latest(stock);
    }

    @Override
    public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market)
        throws IOException, InterruptedException {
        Map<String, GlobalQuote> live = Map.of();
        try {
            live = tencent.fetch(codes, market);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            LOG.debug("[cloud] 批量实时报价不可用，回退收盘快照: {}", e.getMessage());
        }
        if (live.isEmpty()) return fallback.latestBatch(codes, market);
        var out = new LinkedHashMap<String, GlobalQuote>();
        var missing = new java.util.ArrayList<String>();
        for (String code : codes) {
            var quote = live.get(code);
            if (usable(quote)) out.put(code, quote);
            else missing.add(code);
        }
        if (!missing.isEmpty()) {
            try {
                out.putAll(fallback.latestBatch(missing, market));
            } catch (Exception e) {
                LOG.debug("[cloud] 批量报价回退失败: {}", e.getMessage());
            }
        }
        return out;
    }

    private static boolean usable(GlobalQuote quote) {
        return quote != null && quote.curPrice() != null && quote.curPrice().signum() > 0;
    }
}
