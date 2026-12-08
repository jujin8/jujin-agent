package com.jujin.agent.abilities.memory;

import com.jujin.agent.assess.memory.MemoryExtractor;

import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.InMemoryAgentMemoryRepository;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回合末抽取的三条边界：**已有记忆要喂回去**（否则挡不住近义重复）·
 * **闲聊不花钱**（门槛）· **失败不抛出**（旁路不能影响已完成的回答）。
 */
class MemoryExtractorTest {

    /** 记录收到的提示词与 payload，返回预案 JSON。 */
    private static class Capture implements LlmClient {
        String system;
        String payload;
        int calls;
        JsonObject response = JsonUtils.parseObject("{\"memories\":[]}");

        @Override
        public JsonObject chatStructured(String systemPrompt, String userMessage) {
            this.system = systemPrompt;
            this.payload = userMessage;
            this.calls++;
            return response;
        }

        @Override
        public JsonObject chatTurn(List<Map<String, Object>> messages, List<Tool> tools) {
            throw new UnsupportedOperationException("抽取器不走工具循环");
        }
    }

    @Test
    void payloadCarriesKnownMemoriesAndRules(@TempDir Path home) {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        store.remember("local", "preference", "用户只做中线，持仓 1–3 个月", "tool");
        var llm = new Capture();
        llm.response = JsonUtils.parseObject(
            "{\"memories\":[{\"kind\":\"preference\",\"text\":\"用户不碰 ST 股\"}]}");

        int written = new MemoryExtractor(llm, store).extract(
            "local", "s1",
            List.of(AgentMessage.user("记住：我不碰 ST，只做中线"), AgentMessage.assistant("好")));

        assertEquals(1, written);
        assertEquals(1, llm.calls);
        assertTrue(llm.payload.contains("已经记住的"), llm.payload);
        assertTrue(llm.payload.contains("用户只做中线"),
            "已有记忆必须进 payload —— 否则模型会把同一条换个说法再写一遍：" + llm.payload);
        assertTrue(llm.system.contains("不要重复"), "规则里要明说，不能只靠示例");
    }

    /** 短句 + 无长期信号词 → 连一次模型调用都不该花。 */
    @Test
    void smallTalkDoesNotCostModelCall(@TempDir Path home) {
        var llm = new Capture();
        var extractor = new MemoryExtractor(llm, new AgentMemoryStore(new InMemoryAgentMemoryRepository()));

        assertEquals(0, extractor.extract("local", "s1",
            List.of(AgentMessage.user("茅台多少钱"))));
        assertEquals(0, llm.calls);
    }

    /** 抽取是旁路：模型挂了也不能让一次成功的回答变成异常。 */
    @Test
    void modelFailureIsSwallowed(@TempDir Path home) {
        var llm = new Capture() {
            @Override
            public JsonObject chatStructured(String systemPrompt, String userMessage) {
                throw new IllegalStateException("网络断了");
            }
        };

        assertEquals(0, new MemoryExtractor(llm, new AgentMemoryStore(new InMemoryAgentMemoryRepository())).extract(
            "local", "s1", List.of(AgentMessage.user("记住：我以后只做中线"))));
    }

    /** 纯行情描述与问句要挡住（模型偶尔会把它们写成"用户关注 X"）。 */
    @Test
    void oneOffContentIsFiltered(@TempDir Path home) {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        var llm = new Capture();
        llm.response = JsonUtils.parseObject(
            "{\"memories\":[{\"kind\":\"fact\",\"text\":\"今天茅台涨了 2.3%\"},"
                + "{\"kind\":\"fact\",\"text\":\"这只票能买吗？\"}]}");

        assertEquals(0, new MemoryExtractor(llm, store).extract(
            "local", "s1", List.of(AgentMessage.user("记住：我今天看到茅台涨了，能不能买？"))));
        assertTrue(store.all("local").isEmpty());
    }
    @Test
    void stockFactsAreWrittenToSymbolScope(@TempDir Path home) {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        var llm = new Capture();
        llm.response = JsonUtils.parseObject(
            "{\"memories\":[{\"kind\":\"fact\",\"text\":\"用户持有贵州茅台（600519）\"}]}");

        assertEquals(1, new MemoryExtractor(llm, store).extract("local", "s1",
            List.of(AgentMessage.user("记住：我持有贵州茅台 600519"))));
        var e = store.all("local").get(0);
        assertEquals("symbol", e.scope());
        assertEquals("600519", e.symbol());
        assertFalse(e.observedAt().isBlank());
    }

    @Test
    void multipleCodesStayAccountScoped() {
        assertEquals("", MemoryExtractor.singleCode("用户同时关注 600519 和 000858"));
        assertEquals("600519", MemoryExtractor.singleCode("用户持有贵州茅台（600519）"));
    }

}
