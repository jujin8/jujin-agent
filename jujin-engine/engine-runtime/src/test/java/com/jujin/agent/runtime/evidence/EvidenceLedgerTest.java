package com.jujin.agent.runtime.evidence;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.storage.evidence.Evidence;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 跨轮证据卡片：从会话事件流恢复、去重、有界、坏数据不抛。 */
class EvidenceLedgerTest {

    private static EventProtocol.Envelope evidenceEvent(long seq, List<Map<String, Object>> entries) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, EvidenceLedger.EVENT_TYPE,
            Instant.parse("2026-12-11T02:00:00Z").toEpochMilli(),
            Map.of("maxSeq", entries.size(), "entries", entries));
    }

    private static Map<String, Object> card(String id, String title, String summary) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("title", title);
        m.put("uri", "https://example.com/" + id.toLowerCase());
        m.put("siteName", "example.com");
        m.put("publishedAt", "2026-12-01");
        m.put("summary", summary);
        return m;
    }

    @Test
    void rendersCardsWithStableNumberingInstruction() {
        var block = EvidenceLedger.promptBlock(List.of(
            evidenceEvent(1, List.of(card("E1", "公告一", "摘要一"))),
            evidenceEvent(2, List.of(card("E2", "公告二", "摘要二")))));

        assertTrue(block.contains("[E1]"), block);
        assertTrue(block.contains("[E2]"), block);
        assertTrue(block.contains("公告一") && block.contains("公告二"), block);
        assertTrue(block.contains("编号跨轮有效"), block);
        assertTrue(block.contains("[E#]"), "必须要求正文标注引用编号: " + block);
        assertTrue(block.contains("不得改写或重新编号"), block);
        assertTrue(block.contains("2026-12-01"), "发布日期应带上: " + block);
        assertTrue(block.contains("https://example.com/e1"), block);
    }

    @Test
    void duplicateIdsKeepOneCardWithLatestContent() {
        var block = EvidenceLedger.promptBlock(List.of(
            evidenceEvent(1, List.of(card("E1", "旧标题", "旧摘要"))),
            evidenceEvent(2, List.of(card("E1", "新标题", "新摘要"), card("E2", "另一条", "摘要二")))));

        assertEquals(1, block.split("\\[E1\\]", -1).length - 1, "同一 E# 只能出现一次: " + block);
        assertTrue(block.contains("新标题") && block.contains("新摘要"), block);
        assertFalse(block.contains("旧标题"), block);
        assertTrue(block.contains("[E2]"), block);
    }

    @Test
    void keepsOnlyMostRecentCards() {
        var events = new ArrayList<EventProtocol.Envelope>();
        for (int i = 1; i <= 25; i++) {
            events.add(evidenceEvent(i, List.of(card("E" + i, "标题" + i, "摘要" + i))));
        }
        var block = EvidenceLedger.promptBlock(events);

        assertEquals(EvidenceLedger.MAX_PROMPT_CARDS,
            block.split("\\n- \\[E", -1).length - 1, "最多 20 张卡片: " + block);
        assertFalse(block.contains("[E1]"), "最早的卡片应被截掉");
        assertFalse(block.contains("[E5]"));
        assertTrue(block.contains("[E6]"), "应保留最近 20 条（E6..E25）：" + block);
        assertTrue(block.contains("[E25]"));
    }

    @Test
    void brokenEntriesAreSkippedWithoutThrowing() {
        var badDate = card("E2", "坏日期", "摘要");
        badDate.put("publishedAt", "not-a-date");
        Map<String, Object> noId = new LinkedHashMap<>(card("E3", "无 id", "摘要"));
        noId.remove("id");

        var events = List.of(
            new EventProtocol.Envelope(EventProtocol.VERSION, 1, "message", 0, Map.of()), // 非证据事件
            new EventProtocol.Envelope(EventProtocol.VERSION, 2, EvidenceLedger.EVENT_TYPE, 0,
                Map.of("entries", "not-a-list")),
            new EventProtocol.Envelope(EventProtocol.VERSION, 3, EvidenceLedger.EVENT_TYPE, 0,
                Map.of("entries", List.of("not-a-map", noId))),
            evidenceEvent(4, List.of(card("E1", "正常", "正常摘要"), badDate)));

        String block = assertDoesNotThrow(() -> EvidenceLedger.promptBlock(events));
        assertTrue(block.contains("[E1]"), block);
        assertTrue(block.contains("[E2]"), "坏日期只丢日期，不应丢整张卡片: " + block);
        assertFalse(block.contains("not-a-date"), block);
        assertFalse(block.contains("[E3]"), "缺 id 的条目必须跳过: " + block);
    }

    @Test
    void emptyOrMissingEntriesRenderEmptyBlock() {
        assertEquals("", EvidenceLedger.promptBlock(null));
        assertEquals("", EvidenceLedger.promptBlock(List.of()));
        assertEquals("", EvidenceLedger.promptBlock(List.of(
            evidenceEvent(1, List.of()),
            new EventProtocol.Envelope(EventProtocol.VERSION, 2, EvidenceLedger.EVENT_TYPE, 0,
                Map.of()))));
    }

    @Test
    void assignmentStillWorksAfterAddingRenderer() {
        var ledger = new EvidenceLedger();
        var evidence = new Evidence("web", "标题", "https://example.com/a", "正文",
            MarketTime.today(), Instant.now(), null, "", false, "");
        var assigned = ledger.assign(evidence);
        assertEquals("E1", assigned.id());
        assertEquals(1, ledger.lastSeq());
        assertEquals(1, ledger.entries().size());
    }
}
