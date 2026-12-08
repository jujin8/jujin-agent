package com.jujin.agent.market.evidence;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.EvidenceQuery;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.storage.evidence.EvidenceStatus;
import com.jujin.agent.storage.model.NewsArticle;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 财经新闻源：免费、带日期与来源；**空结果与"没配置"必须分开**（这里恒可用）。 */
class NewsSourceTest {

    private static EvidenceScope scope() {
        return new EvidenceScope("local", Market.CN, null, "test");
    }

    @Test
    void mapsArticlesWithDateAndSource() {
        var src = new NewsSource((q, m, f, t) -> List.of(
            new NewsArticle("某公告", "内容摘要", "东方财富", LocalDate.of(2026, 11, 10), "https://ex.example/a")));
        var r = src.retrieve(EvidenceQuery.keywords("中远海能", 5), scope());

        assertEquals(EvidenceStatus.OK, r.status());
        assertEquals("https://ex.example/a", r.items().get(0).uri());
        assertEquals(LocalDate.of(2026, 11, 10), r.items().get(0).dated());
        assertEquals("东方财富", r.items().get(0).authority());
    }

    /** asOf 传给底层（历史模式只看当时之前的新闻）。 */
    @Test
    void passesAsOfDown() {
        var seen = new LocalDate[]{null};
        var src = new NewsSource((q, m, f, t) -> {
            seen[0] = t;
            return List.of();
        });
        var scoped = new EvidenceScope("local", Market.CN, LocalDate.of(2026, 6, 1), "test");
        src.retrieve(EvidenceQuery.keywords("x", 1), scoped);
        assertEquals(LocalDate.of(2026, 6, 1), seen[0]);
    }

    @Test
    void emptySaysItIsNotProof() {
        var src = new NewsSource((q, m, f, t) -> List.of());
        var r = src.retrieve(EvidenceQuery.keywords("x", 1), scope());
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertTrue(r.note().contains("不代表网上没有"), r.note());
    }

    @Test
    void lookupFailureIsBadResponse() {
        var src = new NewsSource((q, m, f, t) -> {
            throw new IllegalStateException("net down");
        });
        var r = src.retrieve(EvidenceQuery.keywords("x", 1), scope());
        assertEquals(EvidenceStatus.BAD_RESPONSE, r.status());
    }
}
