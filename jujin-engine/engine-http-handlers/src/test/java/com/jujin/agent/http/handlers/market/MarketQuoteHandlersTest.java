package com.jujin.agent.http.handlers.market;

import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarketQuoteHandlersTest {

    @Test
    void quoteViewPreservesUnknownVolumeAsNull() {
        var quote = GlobalQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台")
            .curPrice(new BigDecimal("1680.00"))
            .lastClose(new BigDecimal("1650.00"))
            .volume(0)
            .source("test")
            .build();

        var view = MarketQuoteHandlers.toView(quote);

        assertEquals("600519", view.code());
        assertEquals("贵州茅台", view.name());
        assertNull(view.volume(), "停牌/无成交时成交量应为 null，而不是 0");
        assertEquals(0, new BigDecimal("1.8200").compareTo(
            view.changePct().setScale(4, java.math.RoundingMode.HALF_UP)));
    }

    @Test
    void barViewMapsOhlcv() {
        KLineBar bar = new KLineBar() {
            @Override public LocalDate date() { return LocalDate.of(2026, 12, 8); }
            @Override public BigDecimal open() { return new BigDecimal("10"); }
            @Override public BigDecimal high() { return new BigDecimal("11"); }
            @Override public BigDecimal low() { return new BigDecimal("9"); }
            @Override public BigDecimal close() { return new BigDecimal("10.5"); }
            @Override public long volume() { return 1000; }
            @Override public BigDecimal amount() { return new BigDecimal("10500"); }
        };

        var views = MarketQuoteHandlers.toBarList(List.of(bar));

        assertEquals(1, views.size());
        assertEquals("2026-12-08", views.get(0).date());
        assertEquals(0, new BigDecimal("10.5").compareTo(views.get(0).close()));
        assertEquals(1000, views.get(0).volume());
    }
}
