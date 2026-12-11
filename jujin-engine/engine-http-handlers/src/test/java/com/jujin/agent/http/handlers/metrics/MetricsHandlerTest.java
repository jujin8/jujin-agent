package com.jujin.agent.http.handlers.metrics;

import com.jujin.agent.app.MetricsCollector;
import com.jujin.agent.http.dto.MetricsViews;
import com.jujin.agent.http.handlers.HttpExchangeStub;
import com.jujin.freeway.commons.metrics.NoopMetrics;
import com.jujin.freeway.ioc.event.EventBus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MetricsHandlerTest {

    @Test
    void reportIsReturnedAsSystemMetricsView() throws Exception {
        var bus = new EventBus(NoopMetrics.INSTANCE, List.of(), null);
        try {
            var ex = HttpExchangeStub.get();
            new MetricsHandler(new MetricsCollector(bus)).handle(ex.exchange());

            assertEquals(200, ex.status());
            assertInstanceOf(MetricsViews.SystemReport.class, ex.json());
        } finally {
            bus.close();
        }
    }
}
