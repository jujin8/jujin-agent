package com.jujin.agent.market.client;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.Market;

import com.jujin.agent.market.client.TencentQuoteClient;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TencentQuoteClientTest {

    @Test
    @Tag("network")
    void fetchesMoutaiQuote() throws Exception {
        var client = new TencentQuoteClient();
        var q = client.fetchOne(StockIdentity.of("600519", Market.CN));
        assertNotNull(q);
        assertEquals("600519", q.code());
        String cleanName = q.name().replaceAll("^[A-Z*]+", "").strip();
        assertFalse(cleanName.isBlank(), "Name should be non-empty: " + q.name());
        assertNotNull(q.curPrice());
        System.out.println(q.name() + " price=" + q.curPrice()
            + " PE=" + q.pe() + " PB=" + q.pb()
            + " marketCap=" + q.totalValue());
        assertTrue(q.curPrice().doubleValue() > 100, "Price should be > 100");
    }

    /**
     * US/HK 的字段布局回归：35/36 是币种与成交量，48/49 才是 52 周高低，39 是 PE。
     *
     * <p>旧实现把 f35（"USD"/"HKD"）当 52 周最高去 `new BigDecimal`，直接抛异常，
     * 整条行情被丢掉 —— 腾讯兜底长期静默返回空。这里用真实报文钉住索引。
     */
    @Test
    void parsesUsAndHkFieldsByProviderLayout() {
        String us = """
            v_usAAPL="200~苹果~AAPL.OQ~352.45~351.91~351.94~34209928~0~0~354.64~80~0~0~0~0~0~0~0~0~355.00~5640~0~0~0~0~0~0~0~0~~2026-11-18 16:00:01~0.54~0.15~356.42~351.47~USD~34209928~12083450236~0.24~39.25~~39.25~~1.41~51186.70429~51218.67546~Apple Inc.~8.98~360.83~242.57~-5560~45.69~0.30~51218.67546~30.10~-0.81~GP~142.26~34.61~0.92~2.54~13.82~14532182000~14523110878~0.88~39.25~1.07~353.21~~~~~";
            """;
        String hk = """
            v_r_hk00700="100~腾讯控股~00700~347.800~372.800~361.800~66487361.0~0~0~347.800~0~0~0~0~0~0~0~0~0~347.800~0~0~0~0~0~0~0~0~0~66487361.0~2026/11/19 15:09:40~-25.000~-6.71~365.000~345.000~347.800~66487361.0~23359658196.480~0~12.70~~0~0~5.36~31624.2187~31624.2187~TENCENT~1.53~633.700~345.000~3.03~18.41~0~0~0~0~0~11.50~2.24~0.73~100~-41.42~-12.79~GP~19.38~10.24~-19.19~-9.05~-21.31~9092644829.00~9092644829.00~11.46~5.315~351.340~-32.16~HKD~1~30";
            """;
        var client = new TencentQuoteClient();

        var usQuote = client.parse(us, List.of("AAPL"), Market.US).get("AAPL");
        assertNotNull(usQuote, "US 行情不能被币种字段搞崩");
        assertEquals(352.45, usQuote.curPrice().doubleValue(), 1e-9);
        assertEquals(360.83, usQuote.high52w().doubleValue(), 1e-9);
        assertEquals(242.57, usQuote.low52w().doubleValue(), 1e-9);
        assertEquals(39.25, usQuote.pe().doubleValue(), 1e-9);
        assertNull(usQuote.pb(), "该接口没有可靠 PB 字段，不能拿类型文本冒充");

        var hkQuote = client.parse(hk, List.of("00700"), Market.HK).get("00700");
        assertNotNull(hkQuote);
        assertEquals(633.700, hkQuote.high52w().doubleValue(), 1e-9);
        assertEquals(345.000, hkQuote.low52w().doubleValue(), 1e-9);
        assertEquals(12.70, hkQuote.pe().doubleValue(), 1e-9);
        assertEquals(66487361L, hkQuote.volume(), "港股成交量是带小数的字符串");
        assertNull(hkQuote.pb());
    }

    @Test
    @Tag("network")
    void batchFetch() throws Exception {
        var client = new TencentQuoteClient();
        var results = client.fetch(List.of("600519", "000858", "688017"), Market.CN);
        assertEquals(3, results.size());
        assertNotNull(results.get("600519"));
        assertNotNull(results.get("000858"));
        assertNotNull(results.get("688017"));
        results.forEach((code, q) ->
            System.out.println(code + " " + q.name() + " " + q.curPrice()));
    }
}
