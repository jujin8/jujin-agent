package com.jujin.agent.abilities.memory;

import com.jujin.agent.assess.memory.MemoryReranker;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.memory.AgentMemoryStore.Entry;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 语义补漏的三条边界：**只追加**、**没证据不调用**、**失败就退回词法**。
 */
class MemoryRerankerTest {

    private static Entry entry(String id, String text) {
        return entry(id, "decision", text);
    }

    private static Entry entry(String id, String kind, String text) {
        return new Entry(id, kind, text, "2026-11-01 10:00:00", "2026-11-01 10:00:00", "tool");
    }

    private static class Fake implements LlmClient {
        int calls;
        JsonObject resp = JsonUtils.parseObject("{\"ids\":[]}");
        boolean fail;

        @Override
        public JsonObject chatStructured(String systemPrompt, String userMessage) throws java.io.IOException {
            calls++;
            if (fail) throw new java.io.IOException("网络断了");
            return resp;
        }

        @Override
        public JsonObject chatTurn(List<Map<String, Object>> messages, List<Tool> tools) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void addsOneEntryThatLexicalMissed() {
        var fake = new Fake();
        fake.resp = JsonUtils.parseObject("{\"ids\":[1]}");
        var reranker = new MemoryReranker(fake, true, true);

        var lexical = List.of(entry("m-1", "用户不做融资融券，不加杠杆"));
        var candidates = List.of(
            entry("m-1", "用户不做融资融券，不加杠杆"),
            entry("m-2", "用户最大可接受回撤 15%"));

        var extra = reranker.suggest("杠杆", lexical, candidates);

        assertEquals(1, extra.size());
        assertEquals("m-2", extra.get(0).id(), "只能返回词法没命中的那条");
        assertEquals(1, fake.calls);
    }

    /** 关键词一条都没命中时不该调用模型 —— 没有证据的"补漏"就是联想。 */
    @Test
    void doesNotCallModelWithoutLexicalEvidence() {
        var fake = new Fake();
        var reranker = new MemoryReranker(fake, true, true);
        var candidates = List.of(entry("m-1", "用户不碰 ST 股"));

        assertTrue(reranker.suggest("光伏", List.of(), candidates).isEmpty());
        assertEquals(0, fake.calls);
    }

    @Test
    void disabledDoesNotCallModel() {
        var fake = new Fake();
        var reranker = new MemoryReranker(fake, false, true);
        assertFalse(reranker.enabled());
        assertTrue(reranker.suggest("杠杆",
            List.of(entry("m-1", "a")), List.of(entry("m-2", "b"))).isEmpty());
        assertEquals(0, fake.calls);
    }

    @Test
    void failureFallsBackQuietly() {
        var fake = new Fake();
        fake.fail = true;
        var reranker = new MemoryReranker(fake, true, true);
        assertTrue(reranker.suggest("杠杆",
            List.of(entry("m-1", "a")), List.of(entry("m-2", "b"))).isEmpty());
        assertEquals(1, fake.calls);
    }

    /** 触发闸：只对"规则/约束"类查询补漏，问个股/行情不补。 */
    @Test
    void constraintQueryClassifier() {
        for (String q : new String[]{"止损怎么执行", "仓位上限", "能不能加杠杆",
            "ST 股能买吗", "我最多能亏多少", "亏损"}) {
            assertTrue(MemoryReranker.isConstraintQuery(q), q);
        }
        for (String q : new String[]{"茅台还在吗", "股", "5%", "用户说过什么", "光伏",
            "22 条里的 20% 是多少"}) {
            assertFalse(MemoryReranker.isConstraintQuery(q), q);
        }
    }

    @Test
    void nonConstraintQueryDoesNotCallModel() {
        var fake = new Fake();
        fake.resp = JsonUtils.parseObject("{\"ids\":[1]}");
        var reranker = new MemoryReranker(fake, true, true);
        assertTrue(reranker.suggest("茅台还在吗",
            List.of(entry("m-1", "用户持有 600519")),
            List.of(entry("m-2", "用户上次说跌破就减半"))).isEmpty());
        assertEquals(0, fake.calls);
    }

    /** 防御：候选池已经只收 decision，补漏器自己再挡一次非 decision。 */
    @Test
    void ignoresNonDecisionCandidates() {
        var fake = new Fake();
        fake.resp = JsonUtils.parseObject("{\"ids\":[1]}");
        var reranker = new MemoryReranker(fake, true, true);
        assertTrue(reranker.suggest("杠杆",
            List.of(entry("m-1", "a")),
            List.of(entry("m-2", "preference", "用户最大可接受回撤 15%"))).isEmpty());
    }

    @Test
    void ignoresOutOfRangeOrDuplicateIds() {
        var fake = new Fake();
        fake.resp = JsonUtils.parseObject("{\"ids\":[9]}");
        var reranker = new MemoryReranker(fake, true, true);
        assertTrue(reranker.suggest("杠杆",
            List.of(entry("m-1", "a")), List.of(entry("m-2", "b"))).isEmpty());

        fake.resp = JsonUtils.parseObject("{\"ids\":[1,2]}");
        var onlyOne = reranker.suggest("杠杆",
            List.of(entry("m-1", "a")),
            List.of(entry("m-2", "b"), entry("m-3", "c")));
        assertEquals(1, onlyOne.size(), "最多追加 1 条");
    }
}
