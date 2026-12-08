package com.jujin.agent.abilities.memory;

import com.jujin.agent.assess.memory.MemoryExtractor;

import com.jujin.agent.assess.memory.MemoryReranker;

import com.jujin.agent.assess.memory.EntityLinker;

import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.InMemoryAgentMemoryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆工具的三条行为：**写得进、查得到、删得掉**，且声明诚实（写操作要审批）。
 */
class MemoryAbilityTest {

    private static Map<String, Tool> tools(Path home) {
        return new MemoryAbility(new AgentMemoryStore(new InMemoryAgentMemoryRepository()))
            .toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
    }

    @Test
    void declaresFourTools(@TempDir Path home) {
        var t = tools(home);
        assertEquals(java.util.Set.of("memory_search", "memory_read",
            "memory_write", "memory_forget"), t.keySet());
        assertEquals(Sensitivity.READ, t.get("memory_search").sensitivity());
        assertEquals(Sensitivity.READ, t.get("memory_read").sensitivity());
        assertEquals(Sensitivity.WRITE, t.get("memory_write").sensitivity());
        assertEquals(Sensitivity.WRITE, t.get("memory_forget").sensitivity());
    }

    @Test
    void writeThenSearch(@TempDir Path home) throws Exception {
        var t = tools(home);
        String saved = t.get("memory_write").invoke(
            Map.of("text", "用户偏好高股息，回避周期股", "kind", "preference")).text();
        assertTrue(saved.contains("已记住"), saved);
        assertTrue(saved.contains("m-"), saved);

        String found = t.get("memory_search").invoke(Map.of("query", "高股息")).text();
        assertTrue(found.contains("高股息"), found);
        assertTrue(found.contains("偏好"), found);
    }

    /** 写/删的状态：空白正文与未找到是 FAILED，成功与重复写入是 OK。 */
    @Test
    void writeAndForgetStatuses(@TempDir Path home) throws Exception {
        var t = tools(home);
        assertEquals(ToolStatus.FAILED, t.get("memory_write")
            .invoke(Map.of("text", "  ")).status());
        assertEquals(ToolStatus.OK, t.get("memory_write")
            .invoke(Map.of("text", "用户不做短线")).status());
        assertEquals(ToolStatus.OK, t.get("memory_write")
            .invoke(Map.of("text", "用户不做短线")).status(), "重复写入是幂等成功");
        assertEquals(ToolStatus.FAILED, t.get("memory_forget")
            .invoke(Map.of("id", "m-nope")).status());
    }

    /** 重复写入返回"没写入"，而不是报错 —— 用户重复交代不是故障。 */
    @Test
    void duplicateWriteIsAQuietNoop(@TempDir Path home) throws Exception {
        var t = tools(home);
        t.get("memory_write").invoke(Map.of("text", "用户不做短线"));
        String second = t.get("memory_write").invoke(Map.of("text", "用户不做短线。")).text();
        assertTrue(second.contains("没有写入"), second);
    }

    @Test
    void searchWithoutMemoryExplainsHowToWrite(@TempDir Path home) throws Exception {
        String r = tools(home).get("memory_search").invoke(Map.of("query", "止损")).text();
        assertTrue(r.contains("还没有任何长期记忆"), r);
        assertTrue(r.contains("memory_write"), "空的时候要告诉模型下一步怎么做");
    }

    @Test
    void searchMissIsNotSilentFallback(@TempDir Path home) throws Exception {
        var t = tools(home);
        t.get("memory_write").invoke(Map.of("text", "用户单票上限 20%"));
        String miss = t.get("memory_search").invoke(Map.of("query", "美股期权")).text();
        assertTrue(miss.contains("没有匹配"), miss);
    }

    @Test
    void forgetById(@TempDir Path home) throws Exception {
        var t = tools(home);
        String saved = t.get("memory_write").invoke(Map.of("text", "用户持有 600519")).text();
        String id = saved.substring(saved.indexOf("m-"), saved.indexOf("m-") + 10);

        assertTrue(t.get("memory_forget").invoke(Map.of("id", id)).text().contains("已删除"));
        assertTrue(t.get("memory_forget").invoke(Map.of("id", id)).text().contains("没有找到"));
    }

    /** 空正文要挡住：写一条空记忆会让提示词里多一行噪音。 */
    @Test
    void blankWriteRejected(@TempDir Path home) throws Exception {
        String r = tools(home).get("memory_write").invoke(Map.of("text", "   ")).text();
        assertTrue(r.contains("没有写入"), r);
    }

    /** 实体链接：记忆里只写了代码，用户问简称也要能找到。 */
    @Test
    void searchLinksStockNameToCode(@TempDir Path home) throws Exception {
        var t = tools(home);
        t.get("memory_write").invoke(Map.of("text", "用户持有 600519 作为底仓"));

        String found = t.get("memory_search").invoke(Map.of("query", "茅台")).text();
        assertTrue(found.contains("600519"), found);
    }

    /** 通用后缀有多家时不能瞎补：查"银行"不该把招商银行的记忆翻出来。 */
    @Test
    void ambiguousMentionIsNotLinked(@TempDir Path home) throws Exception {
        var linker = EntityLinker.of(List.of(
            new EntityLinker.Stock("600036", "招商银行"),
            new EntityLinker.Stock("601398", "工商银行")));
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        store.remember("local", "fact", "用户持有 600036 作为底仓", "tool");

        var ability = new MemoryAbility(store, linker);
        var tools = ability.toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
        String found = tools.get("memory_search").invoke(Map.of("query", "银行")).text();
        assertTrue(found.contains("没有匹配"), found);
    }

    /** 种子表兜底时，"银行"在种子里恰好只有招商银行，也必须被通用词规则挡住。 */
    @Test
    void genericQueryDoesNotLinkThroughSeeds(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        store.remember("local", "fact", "用户持有 600036 作为底仓", "tool");

        var tools = new MemoryAbility(store).toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
        String found = tools.get("memory_search").invoke(Map.of("query", "银行")).text();
        assertTrue(found.contains("没有匹配"), found);
    }

    /** 词法漏掉的语义相关条目：补漏器追加 1 条，原有召回不丢。 */
    @Test
    void rerankAppendsOneSemanticHit(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        store.remember("local", "fact", "用户不做融资融券，不加杠杆", "tool");
        store.remember("local", "decision", "用户上次说回撤超过 15% 就减仓", "tool");

        var calls = new AtomicInteger();
        var llm = fakeLlm("{\"ids\":[1]}", calls);
        var ability = new MemoryAbility(store, EntityLinker.of(List.of()),
            new MemoryReranker(llm, true, true));
        var tools = ability.toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));

        String found = tools.get("memory_search").invoke(Map.of("query", "杠杆")).text();
        assertTrue(found.contains("杠杆"), found);
        assertTrue(found.contains("回撤超过 15%"), "语义补漏要追加进来：" + found);
        assertEquals(1, calls.get());
    }

    /** 词法命中 5 条（超过阈值 4）时不再花模型调用。 */
    @Test
    void rerankIsSkippedWhenLexicalHitsAreEnough(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        for (int i = 0; i < 5; i++) {
            store.remember("local", "fact", "用户仓位记录 " + i + "：" + i + "0%", "tool");
        }

        var calls = new AtomicInteger();
        var ability = new MemoryAbility(store, EntityLinker.of(List.of()),
            new MemoryReranker(fakeLlm("{\"ids\":[1]}", calls), true, true));
        var tools = ability.toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));

        String found = tools.get("memory_search").invoke(Map.of("query", "仓位")).text();
        assertTrue(found.contains("匹配"), found);
        assertEquals(0, calls.get(), "命中足够时不该调用补漏");
    }

    /** 边界：词法命中正好 4 条时仍然补漏。 */
    @Test
    void rerankTriggersAtUpperBound(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new InMemoryAgentMemoryRepository());
        for (int i = 0; i < 4; i++) {
            store.remember("local", "fact", "用户仓位记录 " + i + "：" + i + "0%", "tool");
        }
        store.remember("local", "decision", "用户上次说回撤超过 15% 就减仓", "tool");

        var calls = new AtomicInteger();
        var ability = new MemoryAbility(store, EntityLinker.of(List.of()),
            new MemoryReranker(fakeLlm("{\"ids\":[1]}", calls), true, true));
        var tools = ability.toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));

        String found = tools.get("memory_search").invoke(Map.of("query", "仓位")).text();
        assertTrue(found.contains("回撤超过 15%"), found);
        assertEquals(1, calls.get());
    }

    private static LlmClient fakeLlm(String json, AtomicInteger calls) {
        return new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(
                    String systemPrompt, String userMessage) {
                calls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> messages, List<Tool> tools) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /** 抽取器的门槛：短句且无长期信号 → 不花模型调用；长期信号 → 放行。 */
    @Test
    void extractorGatesOnCueWords() {
        assertFalse(MemoryExtractor.hasCue("茅台现在多少钱"));
        assertTrue(MemoryExtractor.hasCue("记住，我不碰 ST 股"));
        assertTrue(MemoryExtractor.hasCue("我以后只做中线"));

        assertFalse(MemoryExtractor.looksDurable("今天茅台涨了 2.3%"));
        assertFalse(MemoryExtractor.looksDurable("这只票能买吗？"));
        assertTrue(MemoryExtractor.looksDurable("用户只做中线，持仓 1–3 个月"));
    }
    @Test
    void writeSymbolScopeAndReadByMemoryRead(@TempDir Path home) throws Exception {
        var t = tools(home);
        var saved = t.get("memory_write").invoke(Map.of(
            "text", "用户持有贵州茅台（600519），成本 1400",
            "kind", "fact", "scope", "symbol", "symbol", "600519")).text();
        assertTrue(saved.contains("已记住"), saved);

        var found = t.get("memory_search").invoke(Map.of(
            "query", "茅台", "scope", "symbol", "symbol", "600519")).text();
        assertTrue(found.contains("symbol 600519"), found);
        String id = found.replaceAll("(?s).*id (m-[0-9a-f]+).*", "$1");
        var read = t.get("memory_read").invoke(Map.of("id", id));
        assertEquals(ToolStatus.OK, read.status());
        assertTrue(read.text().contains("scope: symbol 600519"), read.text());
        assertTrue(read.text().contains("用户持有贵州茅台"), read.text());
    }

    @Test
    void symbolScopeRequiresSymbolAndTtlIsValidated(@TempDir Path home) throws Exception {
        var t = tools(home);
        assertEquals(ToolStatus.FAILED, t.get("memory_write").invoke(Map.of(
            "text", "用户持有 600519", "scope", "symbol")).status());
        assertEquals(ToolStatus.FAILED, t.get("memory_write").invoke(Map.of(
            "text", "用户持有 600519", "ttl_days", 9999)).status());
        assertEquals(ToolStatus.FAILED, t.get("memory_read").invoke(Map.of("id", "m-nope")).status());
    }

}
