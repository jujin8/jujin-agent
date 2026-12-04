package com.jujin.agent.market.evidence;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.EvidenceQuery;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.storage.evidence.EvidenceStatus;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 结构化数据 → 证据：**参数错误与"真的没有"必须分开说**。
 *
 * <p>这条源最容易出的问题是"把没采集当成没数据"：本地库为空时回 EMPTY 没错，
 * 但缺参数/未知 topic/取数异常是三种不同的事，回同一句话会让模型无所适从。
 */
class MarketDataSourceTest {

    private static DataItem item(String source, String content) {
        return new DataItem(DataCategory.FUNDAMENTALS, "financial-report", source, 8,
            Instant.parse("2026-11-01T00:00:00Z"), "600519", content);
    }

    private static EvidenceScope scope() {
        return new EvidenceScope("local", Market.CN, null, "test");
    }

    @Test
    void missingParametersSayWhatIsMissing() {
        var src = new MarketDataSource((c, m, a, s) -> List.of());
        assertTrue(src.retrieve(EvidenceQuery.structured(Map.of("topic", "KLINE_DAILY")), scope())
            .note().contains("code"));
        assertTrue(src.retrieve(EvidenceQuery.structured(Map.of("code", "600519")), scope())
            .note().contains("topic"));
    }

    @Test
    void unknownTopicIsNotSilentlyEmpty() {
        var src = new MarketDataSource((c, m, a, s) -> List.of());
        var r = src.retrieve(EvidenceQuery.structured(Map.of("code", "600519", "topic", "NOPE")), scope());
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertTrue(r.note().contains("未知 topic"), r.note());
    }

    @Test
    void mapsItemsWithProvenance() {
        var src = new MarketDataSource((c, m, a, s) -> List.of(item("eastmoney", "营收 1332 亿")));
        var r = src.retrieve(EvidenceQuery.structured(
            Map.of("code", "600519", "topic", "FINANCIALS")), scope());

        assertEquals(EvidenceStatus.OK, r.status());
        var e = r.items().get(0);
        assertEquals("market:FINANCIALS:600519:eastmoney", e.uri());
        assertTrue(e.text().contains("营收"));
        assertEquals(java.time.LocalDate.of(2026, 11, 1), e.dated());
        assertEquals("cred:8", e.authority());
    }

    @Test
    void emptyLibrarySaysSo() {
        var src = new MarketDataSource((c, m, a, s) -> List.of());
        var r = src.retrieve(EvidenceQuery.structured(
            Map.of("code", "600519", "topic", "NEWS")), scope());
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertTrue(r.note().contains("本地没有"));
    }

    @Test
    void queryFailureIsBadResponseNotEmpty() {
        var src = new MarketDataSource((c, m, a, s) -> {
            throw new IllegalStateException("db down");
        });
        var r = src.retrieve(EvidenceQuery.structured(
            Map.of("code", "600519", "topic", "NEWS")), scope());
        assertEquals(EvidenceStatus.BAD_RESPONSE, r.status());
        assertTrue(r.note().contains("db down"));
    }
    /**
     * **公告不是新源，是 POLICY topic 的业务别名。**
     *
     * <p>巨潮公告缓存的读取侧就是 `DataTopic.POLICY`，读取路径/缓存/asOf 语义与其它 topic
     * 完全一样 —— 给"公告"单开一个证据源只会多一条同样的路。
     */
    @Test
    void announcementsAliasToPolicyTopic() {
        var seen = new com.jujin.agent.storage.model.DataTopic[]{null};
        var src = new MarketDataSource((c, m, a, spec) -> {
            seen[0] = spec.topic();
            return List.of(item("local-announcements", "年度报告披露"));
        });

        var r = src.retrieve(EvidenceQuery.structured(
            Map.of("code", "600026", "topic", "announcements")), scope());

        assertEquals(EvidenceStatus.OK, r.status());
        assertEquals(com.jujin.agent.storage.model.DataTopic.POLICY, seen[0],
            "公告必须落到 POLICY topic");
        assertTrue(r.items().get(0).text().contains("年度报告"));
    }

}
