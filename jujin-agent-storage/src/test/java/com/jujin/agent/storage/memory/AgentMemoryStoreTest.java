package com.jujin.agent.storage.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 长期记忆的**存、取、去重、隔离**。
 *
 * <p>这几条断言对应四类会静默发生的故障：重复记忆刷屏（去重失效）、
 * 换账户串味（未分区）、重启失忆（没落盘）、写满不收敛（无上限）。
 */
class AgentMemoryStoreTest {

    private static final String ACC = "local";

    @Test
    void remembersAndReadsBack(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        var e = store.remember(ACC, AgentMemoryStore.KIND_PREFERENCE, "用户只做中线，持仓 1–3 个月", "tool");

        assertNotNull(e);
        assertEquals(1, store.count(ACC));
        assertEquals("用户只做中线，持仓 1–3 个月", store.all(ACC).get(0).text());
        assertEquals("偏好", AgentMemoryStore.kindLabel(e.kind()));
    }

    /** 同一件事说两遍只存一条（标点/空白差异不算新的）。 */
    @Test
    void dedupesByNormalizedText(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        assertNotNull(store.remember(ACC, "fact", "用户不碰 ST 股", "tool"));
        assertNull(store.remember(ACC, "fact", "用户不碰 ST 股。", "turn-end"));
        assertNull(store.remember(ACC, "fact", "  用户不碰 ST 股  ", "tool"));
        assertEquals(1, store.count(ACC));
    }

    @Test
    void blankIsRejected(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        assertNull(store.remember(ACC, "fact", "   ", "tool"));
        assertNull(store.remember(ACC, "fact", null, "tool"));
        assertEquals(0, store.count(ACC));
    }

    /** 未知种类不拒绝写入，落成 note —— 记忆宁可记下来，也不要因为枚举不认就丢掉。 */
    @Test
    void unknownKindFallsBackToNote(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        var e = store.remember(ACC, "随便写的", "用户关注高股息", "tool");
        assertNotNull(e);
        assertEquals(AgentMemoryStore.KIND_NOTE, e.kind());
    }

    @Test
    void forgetRemovesOnlyThatOne(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        var a = store.remember(ACC, "fact", "用户持有 600519", "tool");
        var b = store.remember(ACC, "fact", "用户不做短线", "tool");

        assertTrue(store.forget(ACC, a.id()));
        assertEquals(1, store.count(ACC));
        assertFalse(store.forget(ACC, a.id()), "删第二次要返回 false，不能假装成功");
        assertEquals(b.id(), store.all(ACC).get(0).id());
    }

    /** 中文无空格：按字符二元组检索。 */
    @Test
    void searchMatchesChineseBigrams(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        store.remember(ACC, "preference", "用户偏好高股息，回避周期股", "tool");
        store.remember(ACC, "fact", "用户单票仓位上限 20%", "tool");

        var hits = store.search(ACC, "高股息", 5);
        assertEquals(1, hits.size(), hits.toString());
        assertTrue(hits.get(0).text().contains("高股息"));

        var none = store.search(ACC, "美股", 5);
        assertTrue(none.isEmpty(), "没有匹配就该是空，不要回退成最近几条");
    }

    /**
     * 只有一条记忆时，"全库都有"就是"唯一一条"，不能按"无区分度"丢掉 ——
     * 否则新账户写下的第一条记忆永远搜不到自己（单测从单条开始，正好踩到）。
     */
    @Test
    void singleEntryIsStillSearchable(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        store.remember(ACC, "preference", "用户偏好高股息，回避周期股", "tool");
        assertEquals(1, store.search(ACC, "高股息", 5).size());
        assertEquals(1, store.search(ACC, "高分红", 5).size(), "措辞别名要能对上");
    }

    @Test
    void blankQueryReturnsRecent(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        store.remember(ACC, "fact", "第一条事实", "tool");
        store.remember(ACC, "fact", "第二条事实", "tool");
        assertEquals(2, store.search(ACC, "", 8).size());
        assertEquals(1, store.search(ACC, "", 1).size());
    }

    /** 账户是数据分区：A 的记忆不能出现在 B 的检索里。 */
    @Test
    void accountsAreIsolated(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        store.remember("alice", "fact", "alice 的偏好", "tool");
        store.remember("bob", "fact", "bob 的偏好", "tool");

        assertEquals(1, store.count("alice"));
        assertEquals(1, store.count("bob"));
        assertTrue(store.search("alice", "bob", 5).isEmpty());
        assertTrue(Files.exists(store.file("alice")));
    }

    /** 新实例（= 进程重启）要能读回来。 */
    @Test
    void survivesRestart(@TempDir Path home) throws Exception {
        var first = new AgentMemoryStore(home);
        first.remember(ACC, "decision", "我们约定 20 日线跌破就走", "tool");

        var second = new AgentMemoryStore(home);
        assertEquals(1, second.count(ACC));
        assertEquals("我们约定 20 日线跌破就走", second.all(ACC).get(0).text());
    }

    /** 坏文件不阻断对话：按空处理，且下一次写入能把文件修好。 */
    @Test
    void corruptedFileIsTreatedAsEmpty(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(home);
        Path f = store.file(ACC);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{ this is not json");

        assertEquals(0, store.count(ACC));
        assertNotNull(store.remember(ACC, "fact", "用户只做中线", "tool"));
        assertEquals(1, new AgentMemoryStore(home).count(ACC));
    }

    /** 注入提示的渲染：有内容才输出，且不超过预算。 */
    @Test
    void digestRespectsBudget(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        assertTrue(store.digest(ACC, 10, 500).isEmpty(), "没有记忆就该是空串，不要占位噪声");

        for (int i = 0; i < 20; i++) {
            store.remember(ACC, "fact", "第 " + i + " 条：用户偏好高股息且不做短线", "tool");
        }
        String digest = store.digest(ACC, 10, 200);
        assertFalse(digest.isEmpty());
        assertTrue(digest.length() <= 260, "预算 200 却渲染了 " + digest.length() + " 字");
    }

    /** 条数上限：写满之后仍然有界，且淘汰的是最旧的（不是新写的）。 */
    @Test
    void evictsOldestBeyondCap(@TempDir Path home) {
        var store = new AgentMemoryStore(home);
        for (int i = 0; i < AgentMemoryStore.MAX_ENTRIES + 25; i++) {
            store.remember(ACC, "fact", "事实编号 " + i + " 的正文内容", "tool");
        }
        assertEquals(AgentMemoryStore.MAX_ENTRIES, store.count(ACC));
        assertEquals("事实编号 " + (AgentMemoryStore.MAX_ENTRIES + 24) + " 的正文内容",
            new AgentMemoryStore(home).all(ACC).get(0).text(), "最新一条必须还在");
    }
}
