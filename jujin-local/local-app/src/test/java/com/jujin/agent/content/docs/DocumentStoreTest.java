package com.jujin.agent.content.docs;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 物化通道 + 抓取的两个纯逻辑点（charset / 标题抽取不需要网络）。
 *
 * <p>物化通道解决的是"抓一次用完即弃"：报告里引用的东西必须留得住、能复核、
 * 能被检索。这里钉的是去重、幂等、截断标记与索引容错。
 */
class DocumentStoreTest {

    // ── 物化与去重 ──────────────────────────────────────────

    @Test
    void materialize_writesByContentHash(@TempDir Path homeDir) {
        var store = LocalContentStores.documents(homeDir);

        var ref = store.materialize("local", DocumentStore.Kind.WEB,
            "https://example.com/a", "标题", "正文内容", false, null);

        assertNotNull(ref.sha256());
        assertEquals(64, ref.sha256().length(), "SHA-256 十六进制 64 位");
        assertTrue(Files.exists(homeDir.resolve(StoragePaths.accountDocuments("local"))
            .resolve(ref.sha256() + ".txt")));
        assertEquals("正文内容", store.textOf("local", ref.sha256()).orElseThrow());
        assertEquals(4, ref.chars());
        assertFalse(ref.truncated());
    }

    /** 同内容抓两次 → 同一文件、索引只留一条（按 id 覆盖）。 */
    @Test
    void materialize_isIdempotentForSameContent(@TempDir Path homeDir) {
        var store = LocalContentStores.documents(homeDir);
        var r1 = store.materialize("local", DocumentStore.Kind.WEB, "https://example.com/a", "t", "同样的话", false, null);
        var r2 = store.materialize("local", DocumentStore.Kind.WEB, "https://example.com/a", "t", "同样的话", false, null);

        assertEquals(r1.sha256(), r2.sha256(), "内容相同 → 同哈希");
        assertEquals(1, store.indexSize("local"), "同 id 覆盖，索引不膨胀");
    }

    /** 不同 URL 但内容相同：正文文件复用（按 hash），索引各留一条（按 id）。 */
    @Test
    void sameContentDifferentUrls_shareFileButKeepBothRefs(@TempDir Path homeDir) {
        var store = LocalContentStores.documents(homeDir);
        var r1 = store.materialize("local", DocumentStore.Kind.WEB, "https://a.example/x", "t", "同文", false, null);
        var r2 = store.materialize("local", DocumentStore.Kind.WEB, "https://b.example/y", "t", "同文", false, null);

        assertEquals(r1.sha256(), r2.sha256());
        assertNotEquals(r1.id(), r2.id(), "id 按来源区分");
        assertEquals(2, store.indexSize("local"));
    }

    /** 截断标记必须原样保留 —— 模型据此知道"没读全"。 */
    @Test
    void truncatedFlagSurvives(@TempDir Path homeDir) {
        var store = LocalContentStores.documents(homeDir);
        var ref = store.materialize("local", DocumentStore.Kind.UPLOAD, "研报.pdf", "研报",
            "短正文", true, "2024-06-01");
        var back = store.find("local", ref.id()).orElseThrow();
        assertTrue(back.truncated(), "截断标记丢了，模型就会以为读全了");
        assertEquals("2024-06-01", back.publishedAt(), "发布时间不伪造、也不丢");
    }

    @Test
    void indexSurvivesReopen(@TempDir Path homeDir) {
        LocalContentStores.documents(homeDir).materialize("local",
            DocumentStore.Kind.ARTIFACT, "报告.md", "报告", "正文", false, null);
        assertEquals(1, LocalContentStores.documents(homeDir).indexSize("local"), "索引要能跨实例读到");
    }

    /** 旧 JSONL 索引迁入账户库时，单行坏掉只跳过那一行。 */
    @Test
    void corruptLegacyIndexLine_isSkippedDuringMigration(@TempDir Path homeDir) throws Exception {
        var objects = new com.jujin.agent.local.storage.object.FileObjectStorage(homeDir);
        String good = "{\"id\":\"WEB:ok\",\"kind\":\"WEB\",\"uri\":\"https://ok.example/\","
            + "\"title\":\"t\",\"sha256\":\"abc\",\"chars\":2,\"truncated\":false,"
            + "\"publishedAt\":null,\"fetchedAt\":\"2026-01-01T00:00:00Z\"}\n";
        objects.put("accounts", "local/documents/index.jsonl",
            (good + "{ 这不是 JSON\n").getBytes(StandardCharsets.UTF_8), "application/x-ndjson");

        var store = LocalContentStores.documents(homeDir);
        assertEquals(1, store.indexSize("local"), "坏行被跳过，好行迁入账户库");
        assertTrue(store.find("local", "WEB:ok").isPresent());
        assertTrue(objects.get("accounts", "local/documents/index.jsonl").isEmpty(),
            "迁移完成后旧索引对象必须删除");
    }

    /** 未知 charset 回落 UTF-8（宁可乱码也不抛，且能看出是乱码）。 */
    @Test
    void unknownCharset_fallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8, Charsets.charsetOrUtf8("不存在的字符集"));
        assertEquals(StandardCharsets.UTF_8, Charsets.charsetOrUtf8(null));
        assertEquals(Charset.forName("GBK"), Charsets.charsetOrUtf8("GBK"));
    }

    /** 完整链路：GBK 字节 → 按 charset 解码 → 中文正确（这是"不静默乱码"的验收）。 */
    @Test
    void gbkBytesDecodeToChinese() {
        byte[] gbk = "贵州茅台".getBytes(Charset.forName("GBK"));
        String decoded = new String(gbk, Charsets.charsetOrUtf8(
            Charsets.detectCharset("text/html; charset=GBK", gbk)));
        assertEquals("贵州茅台", decoded);
    }
    /** 抽取正文与索引都按账户隔离；A 的文档不能被 B 找到。 */
    @Test
    void materializedContentIsAccountScoped(@TempDir Path homeDir) {
        var store = LocalContentStores.documents(homeDir);
        var ref = store.materialize("alice", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "alice 的正文", false, null);

        assertEquals("alice 的正文", store.textOf("alice", ref.sha256()).orElseThrow());
        assertTrue(store.find("alice", ref.id()).isPresent());
        assertTrue(store.find("bob", ref.id()).isEmpty());
        assertTrue(store.textOf("bob", ref.sha256()).isEmpty());
        assertEquals(0, store.indexSize("bob"));
    }

    /** 旧全局 outputs/extract 在首次实例化时归入 local，不能继续留在共享根。 */
    @Test
    void legacyGlobalExtractMovesIntoLocal(@TempDir Path homeDir) throws Exception {
        Path legacy = homeDir.resolve(StoragePaths.OUTPUTS_EXTRACT);
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("legacy.txt"), "旧正文");
        Files.writeString(legacy.resolve("index.jsonl"),
            "{\"id\":\"UPLOAD:old\",\"kind\":\"UPLOAD\",\"uri\":\"old.md\","
                + "\"title\":\"旧\",\"sha256\":\"old\",\"chars\":2,\"truncated\":false,"
                + "\"publishedAt\":null,\"fetchedAt\":\"2026-01-01T00:00:00Z\"}\n");

        var store = LocalContentStores.documents(homeDir);

        assertTrue(store.find("local", "UPLOAD:old").isPresent());
        assertTrue(store.find("alice", "UPLOAD:old").isEmpty());
        assertFalse(Files.exists(legacy.resolve("legacy.txt")));
    }

    /** 账户库已有索引时，旧对象仍要清理；旧行只补缺、不覆盖新行。 */
    @Test
    void legacyIndexObjectIsRemovedEvenWhenDbAlreadyHasRows(@TempDir Path homeDir) throws Exception {
        var store = LocalContentStores.documents(homeDir);
        store.materialize("local", DocumentStore.Kind.WEB, "https://new/1", "new", "新正文", false, null);

        var objects = new com.jujin.agent.local.storage.object.FileObjectStorage(homeDir);
        String legacy = "{\"id\":\"WEB:old\",\"kind\":\"WEB\",\"uri\":\"https://old/1\","
            + "\"title\":\"old\",\"sha256\":\"old\",\"chars\":2,\"truncated\":false,"
            + "\"publishedAt\":null,\"fetchedAt\":\"2026-01-01T00:00:00Z\"}\n";
        objects.put("accounts", "local/documents/index.jsonl",
            legacy.getBytes(StandardCharsets.UTF_8), "application/x-ndjson");

        var reopened = LocalContentStores.documents(homeDir);
        assertTrue(reopened.find("local", "WEB:old").isPresent());
        assertTrue(reopened.find("local", "WEB:https://new/1").isPresent());
        assertTrue(objects.get("accounts", "local/documents/index.jsonl").isEmpty());
    }

}
