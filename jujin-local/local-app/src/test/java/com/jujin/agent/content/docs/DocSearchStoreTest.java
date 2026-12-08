package com.jujin.agent.content.docs;

import com.jujin.agent.local.storage.content.LocalContentStores;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本地全文检索 —— 回答"我以前怎么判断的"这类问题的底层。
 *
 * <p>零依赖实现（线性扫描 + 整串/双字计分），所以能在离线环境把行为完整钉住。
 * 换 Lucene 时这些用例应当**继续通过**（它们只断言行为，不断言实现）。
 */
class DocSearchStoreTest {

    private static DocSearchStore storeWith(DocumentStore docs, String... texts) {
        for (int i = 0; i < texts.length; i++) {
            docs.materialize("local", DocumentStore.Kind.WEB, "https://ex.example/" + i, "标题" + i,
                texts[i], false, null);
        }
        return new DocSearchStore(docs);
    }

    @Test
    void findsExactPhrase_andRanksItFirst(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        var search = storeWith(docs,
            "茅台今天涨了三个点，成交放大",
            "光伏硅料价格继续下跌，硅料库存高位",
            "茅台和五粮液对比：茅台估值更高");

        var r = search.search("local", "茅台", 5, null, null, null);
        assertFalse(r.failed());
        assertEquals(2, r.hits().size());
        assertTrue(r.hits().get(0).snippet().contains("茅台"));
        assertTrue(r.hits().get(0).score() >= r.hits().get(1).score(), "按分数降序");
    }

    /** 双字命中：中文无空格分词，整串没命中时靠双字覆盖。 */
    @Test
    void bigramMatching_findsScatteredTerms(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        var search = storeWith(docs, "硅 料 价格 与 硅 片 库存 的 关系");

        var r = search.search("local", "硅料库存", 5, null, null, null);
        assertEquals(1, r.hits().size(), "散落出现也应命中");
        assertTrue(r.hits().get(0).score() > 0);
    }

    @Test
    void emptyCorpus_saysSoDistinctly(@TempDir Path homeDir) {
        var search = new DocSearchStore(LocalContentStores.documents(homeDir));
        var r = search.search("local", "茅台", 5, null, null, null);
        assertFalse(r.failed(), "空语料不是失败");
        assertTrue(r.hits().isEmpty());
        assertTrue(r.note().contains("语料为空"), r.note());
    }

    @Test
    void noMatch_saysSearchedCount(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        var search = storeWith(docs, "无关内容一", "无关内容二");
        var r = search.search("local", "茅台", 5, null, null, null);
        assertTrue(r.hits().isEmpty());
        assertTrue(r.note().contains("2"), "要说清检索了多少篇: " + r.note());
    }

    @Test
    void kindFilter_works(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://a/1", "w", "茅台网页", false, null);
        docs.materialize("local", DocumentStore.Kind.UPLOAD, "研报.pdf", "u", "茅台研报", false, null);
        var search = new DocSearchStore(docs);

        assertEquals(2, search.search("local", "茅台", 10, null, null, null).hits().size());
        var onlyUpload = search.search("local", "茅台", 10, null, null, Set.of(DocumentStore.Kind.UPLOAD));
        assertEquals(1, onlyUpload.hits().size());
        assertEquals("UPLOAD", onlyUpload.hits().get(0).source());
    }

    /** 日期窗口：复盘场景只能看当时已有的东西。 */
    @Test
    void dateWindow_filtersByDate(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://a/old", "t", "茅台旧闻", false, "2023-01-10");
        docs.materialize("local", DocumentStore.Kind.WEB, "https://a/new", "t", "茅台新闻", false, "2024-06-10");
        var search = new DocSearchStore(docs);

        var recent = search.search("local", "茅台", 10,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31), null);
        assertEquals(1, recent.hits().size());
        assertEquals("https://a/new", recent.hits().get(0).uri());
    }

    @Test
    void blankQuery_isRejected(@TempDir Path homeDir) {
        var search = new DocSearchStore(LocalContentStores.documents(homeDir));
        var r = search.search("local", "   ", 5, null, null, null);
        assertTrue(r.hits().isEmpty());
        assertTrue(r.note().contains("查询为空"));
    }

    @Test
    void respectsLimit(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        for (int i = 0; i < 10; i++) {
            docs.materialize("local", DocumentStore.Kind.WEB, "https://x/" + i, "t", "茅台 " + i, false, null);
        }
        var search = new DocSearchStore(docs);
        assertEquals(3, search.search("local", "茅台", 3, null, null, null).hits().size());
    }

    /** 命中必须带日期（复盘判断离不开"这是什么时候的信息"）。 */
    @Test
    void hitsCarryDates(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://d/1", "t", "茅台", false, "2024-06-01");
        var r = new DocSearchStore(docs).search("local", "茅台", 1, null, null, null);
        var h = r.hits().get(0);
        assertEquals("2024-06-01", h.publishedAt());
        assertNotNull(h.fetchedAt(), "抓取时刻必须留");
    }
    /** 检索必须落在账户自己的语料上。 */
    @Test
    void searchIsAccountScoped(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        docs.materialize("alice", DocumentStore.Kind.WEB, "https://a/1", "t", "茅台", false, null);
        var search = new DocSearchStore(docs);

        assertEquals(1, search.search("alice", "茅台", 5, null, null, null).hits().size());
        assertTrue(search.search("bob", "茅台", 5, null, null, null).hits().isEmpty());
        var missing = search.search(null, "茅台", 5, null, null, null);
        assertTrue(missing.failed(), "缺账户必须失败，不能回落到共享语料");
    }

}
