package com.jujin.agent.app;

import com.jujin.agent.llm.LlmUsageTracker;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test MetricsCollector event handling and report generation.
 */
class MetricsCollectorTest {

    @BeforeEach
    void resetUsageTracker() {
        LlmUsageTracker.reset();
    }

    private EventBus createEventBus() {
        // Create minimal container with EventBus
        var container = Freeway.create(binder -> {
            // Empty module - EventBus is automatically provided
        });
        return container.get(EventBus.class);
    }

    @Test
    void testCacheMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish cache events
        bus.publishEvent(new MetricEvent.CacheHit("search", "key1"));
        bus.publishEvent(new MetricEvent.CacheHit("search", "key2"));
        bus.publishEvent(new MetricEvent.CacheMiss("search", "key3"));

        var report = collector.report();
        assertNotNull(report);
        assertNotNull(report.cache());

        assertEquals(2L, report.cache().totalHits());
        assertEquals(1L, report.cache().totalMisses());
        assertEquals(2.0 / 3.0, report.cache().hitRate(), 0.01);
    }

    @Test
    void testDiagnosisMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish diagnosis events
        bus.publishEvent(new MetricEvent.DiagnosisStarted("600519", "CN", "full"));
        bus.publishEvent(new MetricEvent.DiagnosisSuccess("600519", "CN", 5000L));
        bus.publishEvent(new MetricEvent.DiagnosisStarted("AAPL", "US", "light"));
        bus.publishEvent(new MetricEvent.DiagnosisFailure("AAPL", "US", "timeout"));

        var report = collector.report();
        var diag = report.diagnosis();
        assertEquals(2L, diag.total());
        assertEquals(1L, diag.success());
        assertEquals(1L, diag.failed());
        assertEquals(0.5, diag.successRate(), 0.01);
        assertEquals(5000L, diag.lastDurationMs());
    }

    @Test
    void testAdapterLatency() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish adapter latency events
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 100L));
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 200L));
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 150L));

        var report = collector.report();
        var adapters = report.adapters();
        assertTrue(adapters.containsKey("tencent-quote"));

        var stats = adapters.get("tencent-quote");
        assertEquals(3L, stats.count());
        assertEquals(150L, stats.avgMs());
        assertEquals(100L, stats.minMs());
        assertEquals(200L, stats.maxMs());
    }

    @Test
    void testDataCollectionMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        bus.publishEvent(new MetricEvent.DataCollectionComplete(50, 12000L));

        var report = collector.report();
        assertNotNull(report.dataCollection());

        var coll = report.dataCollection();
        assertEquals(50L, coll.stockCount());
        assertEquals(12000L, coll.durationMs());
    }

    @Test
    void testReportStructure() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        var report = collector.report();
        assertNotNull(report);
        assertNotNull(report.uptime());
        assertNotNull(report.startTime());
        assertNotNull(report.cache());
        assertNotNull(report.adapters());
        assertNotNull(report.diagnosis());
        assertNotNull(report.llm());
    }

    @Test
    void testLlmTokensComeFromRealUsageTrackerAndUnknownCostIsNotZeroDollars() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        assertNull(collector.report().dataCollection());
        assertEquals(0L, collector.report().llm().tokensUsed());
        assertEquals("-", collector.report().llm().estimatedCost());

        LlmUsageTracker.record("fast", 1000, 200, 800, 200, 120);
        LlmUsageTracker.record("deep", 500, 100, 400, 100, 80);

        var llm = collector.report().llm();
        assertEquals(1800L, llm.tokensUsed(), "prompt + completion token 必须反映真实用量");
        assertEquals("-", llm.estimatedCost(), "没有计价源时不能伪造 $0.00");
    }
}
