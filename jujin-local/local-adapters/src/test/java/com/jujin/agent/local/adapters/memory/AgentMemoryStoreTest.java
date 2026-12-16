package com.jujin.agent.local.adapters.memory;

import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.MemoryEntryScope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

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
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var e = store.remember(ACC, AgentMemoryStore.KIND_PREFERENCE, "用户只做中线，持仓 1–3 个月", "tool");

        assertNotNull(e);
        assertEquals(1, store.count(ACC));
        assertEquals("用户只做中线，持仓 1–3 个月", store.all(ACC).get(0).text());
        assertEquals("偏好", AgentMemoryStore.kindLabel(e.kind()));
    }

    /** 同一件事说两遍只存一条（标点/空白差异不算新的）。 */
    @Test
    void dedupesByNormalizedText(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        assertNotNull(store.remember(ACC, "fact", "用户不碰 ST 股", "tool"));
        assertNull(store.remember(ACC, "fact", "用户不碰 ST 股。", "turn-end"));
        assertNull(store.remember(ACC, "fact", "  用户不碰 ST 股  ", "tool"));
        assertEquals(1, store.count(ACC));
    }

    /** 同一件事换个说法只留一条，保留信息更全的那份正文。 */
    @Test
    void mergesNearDuplicateWording(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var first = store.remember(ACC, "preference", "用户只做中线，持仓周期 1–3 个月", "tool");
        var merged = store.remember(ACC, "preference", "用户只做中线，持仓 1 到 3 个月", "tool");

        assertNotNull(merged, "近义条目应并进已有条目，而不是新增");
        assertEquals(1, store.count(ACC));
        assertEquals(first.id(), merged.id(), "合并要沿用旧 id（forget 的引用不能失效）");
        assertTrue(merged.text().contains("中线"), merged.text());
    }

    /** 同一句式的数值变化是"改主意"：新值覆盖旧值，不能两条并存。 */
    @Test
    void numericCorrectionSupersedes(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var first = store.remember(ACC, "preference", "用户单票仓位不超过 20%", "tool");
        var second = store.remember(ACC, "preference", "用户单票仓位不超过 10%", "tool");

        assertNotNull(second);
        assertEquals(first.id(), second.id(), "覆盖要沿用旧 id");
        assertEquals(1, store.count(ACC));
        assertTrue(store.all(ACC).get(0).text().contains("10%"));
    }

    /** 模型常见的修正写法：把旧值写在括号里。旧值不能被当成新约束的一部分。 */
    @Test
    void annotatedCorrectionSupersedes(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户单票仓位不超过 20%", "tool");
        store.remember(ACC, "preference", "用户单票仓位上限为 10%（原 20% 已下调）", "tool");

        assertEquals(1, store.count(ACC));
        var text = store.all(ACC).get(0).text();
        assertTrue(text.contains("10%"), text);
        assertFalse(text.contains("原 20%"), "变更说明不该进存储：" + text);
    }

    /** 措辞不同（不超过 / 上限为）但指向同一件事，也要能覆盖。 */
    @Test
    void wordingCorrectionSupersedes(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户单票仓位不超过 20%", "tool");
        store.remember(ACC, "preference", "用户单票仓位上限为 10%", "tool");
        assertEquals(1, store.count(ACC));
        assertTrue(store.all(ACC).get(0).text().contains("10%"));
    }

    @Test
    void periodCorrectionSupersedes(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户只做中线，持仓周期 1–3 个月", "tool");
        store.remember(ACC, "preference", "用户只做中线，持仓周期 3–6 个月", "tool");
        assertEquals(1, store.count(ACC));
        assertTrue(store.all(ACC).get(0).text().contains("3–6"));
    }

    /** 句式不同（单票 vs 总仓位）是两条约束，不能互相覆盖。 */
    @Test
    void differentSubjectsDoNotSupersede(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户单票仓位不超过 20%", "tool");
        store.remember(ACC, "preference", "用户总仓位不超过 60%", "tool");
        assertEquals(2, store.count(ACC));
    }

    /** 事实里的数字可能是不同标的，不能被"数值修正"覆盖掉。 */
    @Test
    void factsAreNotSuperseded(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "fact", "用户持有 600519", "tool");
        store.remember(ACC, "fact", "用户持有 000858", "tool");
        assertEquals(2, store.count(ACC));
    }

    /** 否定翻转是相反的两件事，相似度再高也不能并。 */
    @Test
    void negationFlipDoesNotMerge(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户不碰 ST 股", "tool");
        store.remember(ACC, "preference", "用户碰 ST 股", "tool");
        assertEquals(2, store.count(ACC));
    }

    /** 一条是另一条的展开（补了细节）→ 并成更全的那条。 */
    @Test
    void subsetExpansionMergesToLonger(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户不碰 ST 股", "tool");
        store.remember(ACC, "preference", "用户不碰 ST 股，包括 *ST 与摘帽预期炒作", "tool");

        assertEquals(1, store.count(ACC));
        assertTrue(store.all(ACC).get(0).text().contains("摘帽"), store.all(ACC).get(0).text());
    }

    /** 缩写说法（去掉"纪律"、换"就"）也要能并 —— 靠重叠系数，不是字面相等。 */
    @Test
    void paraphraseStopLossMerges(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户止损纪律：亏损 8% 无条件离场", "tool");
        store.remember(ACC, "preference", "用户亏损 8% 就离场", "tool");
        assertEquals(1, store.count(ACC));
    }

    /**
     * 小数点不能被当成标点剥掉：1.5% 与 15% 是两个不同的数。
     *
     * <p>同一句式视为"改目标" → 15% 覆盖 1.5%；旧写法剥掉小数点时，
     * 第二次会被当成字面重复直接丢弃（返回 null），这里就会失败。
     */
    @Test
    void decimalPointsAreSignificant(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户目标年化 1.5%", "tool");
        var second = store.remember(ACC, "preference", "用户目标年化 15%", "tool");
        assertNotNull(second, "小数点不同不能被当成重复");
        assertEquals(1, store.count(ACC));
        assertTrue(store.all(ACC).get(0).text().contains("15%"),
            store.all(ACC).get(0).text());
    }

    /**
     * 存量合并：dry-run 只出报告、不动文件；apply 之后同一份数据可重复跑（第二次 0 条）。
     */
    @Test
    void consolidateReportsThenApplies(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        seed(home, store,
            "用户只做中线，持仓周期 1–3 个月",
            "用户只做中线，持仓 1 到 3 个月",
            "用户不碰 ST 股");

        var dry = store.consolidate(ACC, true);
        assertEquals(3, dry.before());
        assertEquals(2, dry.after());
        assertEquals(1, dry.merged());
        assertEquals(3, store.count(ACC), "dry-run 不能动数据");
        assertTrue(dry.mergedAway().contains("用户只做中线，持仓 1 到 3 个月"));

        var applied = store.consolidate(ACC, false);
        assertEquals(2, store.count(ACC));
        assertEquals(2, applied.after());
        assertEquals(0, store.consolidate(ACC, false).merged(), "再跑一次应当无事可做");
        assertTrue(new AgentMemoryStore(new FileAgentMemoryRepository(home)).count(ACC) == 2, "合并结果要落盘");
    }

    /** 存量数字修正：同一句式只留最新数值，dry-run 只报告。 */
    @Test
    void consolidateSupersedesNumericCorrections(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        seed(home, store,
            "用户单票仓位不超过 20%",
            "用户单票仓位不超过 10%",
            "用户总仓位不超过 60%");

        var dry = store.consolidate(ACC, true);
        assertEquals(3, dry.before());
        assertEquals(2, dry.after());
        assertEquals(1, dry.merged());
        assertEquals(3, store.count(ACC), "dry-run 不能动数据");

        store.consolidate(ACC, false);
        assertEquals(2, store.count(ACC));
        var texts = store.all(ACC).stream().map(AgentMemoryStore.Entry::text).toList();
        assertTrue(texts.stream().anyMatch(t -> t.contains("10%")), texts.toString());
        assertTrue(texts.stream().anyMatch(t -> t.contains("60%")), texts.toString());
        assertTrue(texts.stream().noneMatch(t -> t.contains("20%")), texts.toString());
    }

    private static void seed(Path home, AgentMemoryStore store, String... texts) throws Exception {
        Path f = new FileAgentMemoryRepository(home).file(ACC);
        Files.createDirectories(f.getParent());
        var root = com.jujin.freeway.commons.json.JsonUtils.object();
        com.jujin.agent.config.StoreFormat.putVersion(root, AgentMemoryStore.FORMAT_VERSION);
        var arr = root.newArray("entries");
        for (int i = 0; i < texts.length; i++) {
            var o = arr.addObject();
            o.put("id", "m-seed" + i);
            o.put("kind", "preference");
            o.put("text", texts[i]);
            o.put("createdAt", "2026-11-01 10:00:00");
            o.put("updatedAt", "2026-11-01 10:00:00");
            o.put("source", "tool");
        }
        Files.writeString(f, com.jujin.freeway.commons.json.JsonUtils.toPrettyJson(root));
    }

    /**
     * rerank 候选池：**只收 decision**，preference / fact / note 都不进来。
     */
    @Test
    void rerankCandidatesAreDecisionOnly(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "decision", "用户上次说 20 日线跌破就减半", "tool");
        store.remember(ACC, "decision", "用户决定跌破 8% 就离场", "tool");
        store.remember(ACC, "decision", "用户决定不加杠杆", "tool");
        store.remember(ACC, "decision", "用户决定只做中线", "tool");
        store.remember(ACC, "preference", "用户止损纪律：亏损 8% 无条件离场", "tool");
        store.remember(ACC, "preference", "用户要求所有建议都给止损位", "tool");
        for (int i = 0; i < 5; i++) {
            store.remember(ACC, "fact", "用户问过 6000" + (10 + i) + " 的财报", "tool");
        }

        var candidates = store.rerankCandidates(ACC, "止损怎么执行", 20);

        assertEquals(4, candidates.size());
        assertTrue(candidates.stream().allMatch(e ->
                AgentMemoryStore.KIND_DECISION.equals(e.kind())),
            "候选池里只能是 decision：" + candidates);
        assertTrue(candidates.stream().anyMatch(e -> e.text().contains("跌破就减半")),
            "词法漏掉的决策要进候选池：" + candidates);
        assertTrue(candidates.stream().noneMatch(e -> e.text().contains("财报")));
    }

    @Test
    void blankIsRejected(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        assertNull(store.remember(ACC, "fact", "   ", "tool"));
        assertNull(store.remember(ACC, "fact", null, "tool"));
        assertEquals(0, store.count(ACC));
    }

    /** 未知种类不拒绝写入，落成 note —— 记忆宁可记下来，也不要因为枚举不认就丢掉。 */
    @Test
    void unknownKindFallsBackToNote(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var e = store.remember(ACC, "随便写的", "用户关注高股息", "tool");
        assertNotNull(e);
        assertEquals(AgentMemoryStore.KIND_NOTE, e.kind());
    }

    @Test
    void forgetRemovesOnlyThatOne(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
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
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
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
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "preference", "用户偏好高股息，回避周期股", "tool");
        assertEquals(1, store.search(ACC, "高股息", 5).size());
        assertEquals(1, store.search(ACC, "高分红", 5).size(), "措辞别名要能对上");
    }

    @Test
    void blankQueryReturnsRecent(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember(ACC, "fact", "第一条事实", "tool");
        store.remember(ACC, "fact", "第二条事实", "tool");
        assertEquals(2, store.search(ACC, "", 8).size());
        assertEquals("第二条事实", store.search(ACC, "", 8).get(0).text(),
            "空查询返回最近的记忆（与 memory_search schema 一致）");
        assertEquals(1, store.search(ACC, "", 1).size());
    }

    /** 账户是数据分区：A 的记忆不能出现在 B 的检索里。 */
    @Test
    void accountsAreIsolated(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        store.remember("alice", "fact", "alice 的偏好", "tool");
        store.remember("bob", "fact", "bob 的偏好", "tool");

        assertEquals(1, store.count("alice"));
        assertEquals(1, store.count("bob"));
        assertTrue(store.search("alice", "bob", 5).isEmpty());
        assertTrue(Files.exists(new FileAgentMemoryRepository(home).file("alice")));
    }

    /** 新实例（= 进程重启）要能读回来。 */
    @Test
    void survivesRestart(@TempDir Path home) throws Exception {
        var first = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        first.remember(ACC, "decision", "我们约定 20 日线跌破就走", "tool");

        var second = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        assertEquals(1, second.count(ACC));
        assertEquals("我们约定 20 日线跌破就走", second.all(ACC).get(0).text());
    }

    /** 坏文件不阻断对话：按空处理，且下一次写入能把文件修好。 */
    @Test
    void corruptedFileIsTreatedAsEmpty(@TempDir Path home) throws Exception {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        Path f = new FileAgentMemoryRepository(home).file(ACC);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{ this is not json");

        assertEquals(0, store.count(ACC));
        assertNotNull(store.remember(ACC, "fact", "用户只做中线", "tool"));
        assertEquals(1, new AgentMemoryStore(new FileAgentMemoryRepository(home)).count(ACC));
    }

    /** 注入提示的渲染：有内容才输出，且不超过预算。 */
    @Test
    void digestRespectsBudget(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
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
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        for (int i = 0; i < AgentMemoryStore.MAX_ENTRIES + 25; i++) {
            store.remember(ACC, "fact", "事实编号 " + i + " 的正文内容", "tool");
        }
        assertEquals(AgentMemoryStore.MAX_ENTRIES, store.count(ACC));
        assertEquals("事实编号 " + (AgentMemoryStore.MAX_ENTRIES + 24) + " 的正文内容",
            new AgentMemoryStore(new FileAgentMemoryRepository(home)).all(ACC).get(0).text(), "最新一条必须还在");
    }
    /** symbol scope：同一条文字在账户/个股下可以不同；检索可按标的过滤。 */
    @Test
    void symbolScopeIsSeparateAndFilterable(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var account = store.remember(ACC, "fact", "用户关注高股息", "tool");
        var symbol = store.remember(ACC, "fact", "用户持有贵州茅台（600519）", "tool",
            MemoryEntryScope.SYMBOL, "600519", Instant.now().toString(), "");

        assertEquals("account", account.scope());
        assertEquals("symbol", symbol.scope());
        assertEquals("600519", symbol.symbol());
        var hits = store.search(ACC, "贵州茅台", 8, MemoryEntryScope.SYMBOL, "600519");
        assertEquals(1, hits.size());
        assertEquals(symbol.id(), hits.get(0).id());
        assertTrue(store.search(ACC, "高股息", 8,
            MemoryEntryScope.SYMBOL, "600519").isEmpty(), "账户级记忆不能冒充个股记忆");
    }

    @Test
    void expiredEntriesAreHiddenFromInjectionAndSearchButReadableForAudit(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        var expired = store.remember(ACC, "fact", "用户短线关注某消息", "tool",
            MemoryEntryScope.ACCOUNT, "", Instant.now().minusSeconds(60).toString(),
            Instant.now().minusSeconds(1).toString());
        store.remember(ACC, "preference", "用户不碰 ST 股", "tool");

        assertTrue(store.search(ACC, "短线", 8).isEmpty(), "过期记忆不再参与检索");
        assertFalse(store.injectForPrompt(ACC).contains("短线"),
            "过期记忆不再注入 system prompt");
        assertFalse(store.injectIndexForPrompt(ACC).contains("短线"),
            "过期记忆不在索引里");
        assertEquals("用户短线关注某消息", store.find(ACC, expired.id()).orElseThrow().text(),
            "memory_read 仍可审计原文");
    }

    @Test
    void indexIsBoundedAndPointsToReadTool(@TempDir Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        for (int i = 0; i < 30; i++) {
            store.remember(ACC, "fact", "记录编号 " + i + "：用户的一条长期约定", "tool");
        }
        store.remember(ACC, "fact", "用户持有贵州茅台（600519）", "tool",
            MemoryEntryScope.SYMBOL, "600519", Instant.now().toString(), "");

        String index = store.injectIndexForPrompt(ACC);
        assertTrue(index.contains("memory_read(id)"), index);
        assertTrue(index.contains("个股 600519"), "symbol 记忆必须出现在索引: " + index);
        assertTrue(index.contains("另有 "), "截断必须明说: " + index);
        assertTrue(index.length() <= AgentMemoryStore.INDEX_MAX_CHARS + 200,
            "索引超预算: " + index.length());
        assertFalse(index.contains("记录编号 10："), "中间段应让位: " + index);
    }

}
