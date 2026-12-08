package com.jujin.agent.local.market;



import com.jujin.agent.market.source.MarketDataFeed;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.market.client.FuyaoClient;

import com.jujin.agent.local.market.index.StockInfoEnricher;

import com.jujin.agent.local.market.gateway.MarketDataGatewayImpl;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.model.GlobalQuote;

import com.jujin.agent.market.client.HttpGateway;


import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.market.spi.SourceAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回放模式行业/概念前视防护回归 — 2026-10-14 修复。
 *
 * <p>DataAssembler 原来在回测/历史诊断（BACKTEST_DATE 非空）下也调用
 * {@link MarketDataGateway#getStockInfo}，把 Fuyao 的<b>当前</b>行业/概念快照注入
 * 历史日期的 prompt——等于把今天的分类答案递给过去的分析师。金融数据里
 * board/area 是挂牌属性（不变，可用）；industry/conceptTags 会随申万重分类
 * 与题材轮转变化，回放模式必须省略。
 */
class StableStockInfoTest {

    @TempDir
    Path homeDir;

    /** 最小 stocks.jsonl — StockInfoIndex 直接读它。 */
    private void writeStocksIndex() throws IOException {
        Files.createDirectories(homeDir.resolve("market"));
        Files.writeString(homeDir.resolve("market/stocks.jsonl"),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\"}\n");
    }

    /** HttpGateway 桩 — 本测试只读本地索引，任何网络调用都应视为失败。 */
    private static HttpGateway offlineGateway() {
        return new HttpGateway() {
            @Override public HttpResponse<String> send(HttpRequest request) {
                throw new AssertionError("本测试不应发起网络请求");
            }
            @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
                throw new AssertionError("本测试不应发起网络请求");
            }
        };
    }

    private MarketDataGatewayImpl newService() throws IOException {
        return newService(new StockInfoEnricher(homeDir, new FuyaoClient(offlineGateway())));
    }

    /** 允许调用方持有 enricher 引用，以便预置富化缓存。 */
    private MarketDataGatewayImpl newService(StockInfoEnricher enricher) throws IOException {
        return newService(enricher, new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) {
                throw new AssertionError("本测试不应发起行情请求");
            }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                throw new AssertionError("本测试不应发起行情请求");
            }
        });
    }

    private MarketDataGatewayImpl newService(StockInfoEnricher enricher, LatestQuotePort quotes)
            throws IOException {
        writeStocksIndex();
        var index = new StockInfoIndex(homeDir, offlineGateway());
        var store = new KlineStore(homeDir);
        return new MarketDataGatewayImpl(
            store,
            new MarketDataFeed(List.<SourceAdapter>of()),
            quotes,
            index,
            enricher,
            new com.jujin.agent.local.market.normalize.MarketBarIngestor(store));
    }

    @Test
    void gatewayReadsLatestQuoteThroughPort() throws IOException {
        var expected = GlobalQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new java.math.BigDecimal("1500.00")).build();
        var quotes = new LatestQuotePort() {
            @Override public GlobalQuote latest(StockIdentity stock) { return expected; }
            @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
                return Map.of();
            }
        };
        var svc = newService(new StockInfoEnricher(homeDir,
            new FuyaoClient(offlineGateway())), quotes);
        var identity = svc.resolveIdentity("600519", Market.CN);
        assertSame(expected, svc.getQuote(identity));
    }

    /** 有富化缓存时：getStockInfo 带行业/概念，getStockInfoStable 必须剥离。 */
    @Test
    void stableInfoStripsVolatileClassification() throws IOException {
        var enricher = new StockInfoEnricher(homeDir, new FuyaoClient(offlineGateway()));
        var svc = newService(enricher);
        var identity = svc.resolveIdentity("600519", Market.CN);

        // 模拟"今天的"富化结果（回放模式下绝不该看到这些）
        enricher.putCache("600519", "白酒", List.of("国企改革", "MSCI概念"));

        var full = svc.getStockInfo(identity);
        assertNotNull(full);
        assertEquals("白酒", full.industry(), "常规路径仍应返回当前行业");
        assertFalse(full.conceptTags().isEmpty(), "常规路径仍应返回当前概念");

        var stable = svc.getStockInfoStable(identity);
        assertNotNull(stable, "稳定参考数据仍要给出（名称/板块/地区可用）");
        assertTrue(stable.industry() == null || stable.industry().isBlank(),
            "回放模式不得注入当前行业: " + stable.industry());
        assertTrue(stable.conceptTags().isEmpty(),
            "回放模式不得注入当前概念: " + stable.conceptTags());
        // 挂牌属性（board/area）不随时间变，必须原样保留（与常规路径一致）
        assertEquals("贵州茅台", stable.identity().name());
        assertEquals(full.board(), stable.board(), "板块属挂牌属性，必须保留");
        assertEquals(full.area(), stable.area(), "地区属挂牌属性，必须保留");
    }

    /** 无富化缓存时两者等价（都没有行业）— 稳定性契约不依赖缓存状态。 */
    @Test
    void stableInfoMatchesCoreWhenNoEnrichment() throws IOException {
        var svc = newService();
        var identity = svc.resolveIdentity("600519", Market.CN);
        var stable = svc.getStockInfoStable(identity);
        assertNotNull(stable);
        assertTrue(stable.industry() == null || stable.industry().isBlank());
        assertTrue(stable.conceptTags().isEmpty());
    }
}
