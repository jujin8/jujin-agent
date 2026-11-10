package com.jujin.agent.data.web;

import com.jujin.agent.storage.StoragePaths;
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
        var store = new DocumentStore(homeDir);

        var ref = store.materialize(DocumentStore.Kind.WEB,
            "https://example.com/a", "标题", "正文内容", false, null);

        assertNotNull(ref.sha256());
        assertEquals(64, ref.sha256().length(), "SHA-256 十六进制 64 位");
        assertTrue(Files.exists(homeDir.resolve(StoragePaths.OUTPUTS_EXTRACT)
            .resolve(ref.sha256() + ".txt")));
        assertEquals("正文内容", store.textOf(ref.sha256()).orElseThrow());
        assertEquals(4, ref.chars());
        assertFalse(ref.truncated());
    }

    /** 同内容抓两次 → 同一文件、索引只留一条（按 id 覆盖）。 */
    @Test
    void materialize_isIdempotentForSameContent(@TempDir Path homeDir) {
        var store = new DocumentStore(homeDir);
        var r1 = store.materialize(DocumentStore.Kind.WEB, "https://example.com/a", "t", "同样的话", false, null);
        var r2 = store.materialize(DocumentStore.Kind.WEB, "https://example.com/a", "t", "同样的话", false, null);

        assertEquals(r1.sha256(), r2.sha256(), "内容相同 → 同哈希");
        assertEquals(1, store.indexSize(), "同 id 覆盖，索引不膨胀");
    }

    /** 不同 URL 但内容相同：正文文件复用（按 hash），索引各留一条（按 id）。 */
    @Test
    void sameContentDifferentUrls_shareFileButKeepBothRefs(@TempDir Path homeDir) {
        var store = new DocumentStore(homeDir);
        var r1 = store.materialize(DocumentStore.Kind.WEB, "https://a.example/x", "t", "同文", false, null);
        var r2 = store.materialize(DocumentStore.Kind.WEB, "https://b.example/y", "t", "同文", false, null);

        assertEquals(r1.sha256(), r2.sha256());
        assertNotEquals(r1.id(), r2.id(), "id 按来源区分");
        assertEquals(2, store.indexSize());
    }

    /** 截断标记必须原样保留 —— 模型据此知道"没读全"。 */
    @Test
    void truncatedFlagSurvives(@TempDir Path homeDir) {
        var store = new DocumentStore(homeDir);
        var ref = store.materialize(DocumentStore.Kind.UPLOAD, "研报.pdf", "研报",
            "短正文", true, "2024-06-01");
        var back = store.find(ref.id()).orElseThrow();
        assertTrue(back.truncated(), "截断标记丢了，模型就会以为读全了");
        assertEquals("2024-06-01", back.publishedAt(), "发布时间不伪造、也不丢");
    }

    @Test
    void indexSurvivesReopen(@TempDir Path homeDir) {
        new DocumentStore(homeDir).materialize(
            DocumentStore.Kind.ARTIFACT, "报告.md", "报告", "正文", false, null);
        assertEquals(1, new DocumentStore(homeDir).indexSize(), "索引要能跨实例读到");
    }

    /** 单行坏掉只跳过那一行 —— 派生数据不值得为一行崩整表。 */
    @Test
    void corruptIndexLine_isSkipped(@TempDir Path homeDir) throws Exception {
        var store = new DocumentStore(homeDir);
        store.materialize(DocumentStore.Kind.WEB, "https://ok.example/", "t", "好的", false, null);

        Path idx = homeDir.resolve(StoragePaths.OUTPUTS_EXTRACT).resolve("index.jsonl");
        Files.writeString(idx, "{ 这不是 JSON\n", StandardCharsets.UTF_8,
            java.nio.file.StandardOpenOption.APPEND);

        var reopened = new DocumentStore(homeDir);
        assertEquals(1, reopened.indexSize(), "坏行被跳过，好行还在");
    }

    // ── charset（A 股信息源的关键路径）────────────────────────

    @Test
    void charsetFromContentType_handlesCommonForms() {
        assertEquals("GBK", WebFetcher.charsetFromContentType("text/html; charset=GBK"));
        assertEquals("gb2312", WebFetcher.charsetFromContentType("text/html;charset=gb2312"));
        assertEquals("UTF-8", WebFetcher.charsetFromContentType("text/html; Charset=\"UTF-8\""));
        assertNull(WebFetcher.charsetFromContentType("text/html"));
        assertNull(WebFetcher.charsetFromContentType(null));
    }

    @Test
    void charsetFromMeta_detectsAndTolerates() {
        byte[] html = "<html><head><meta charset=\"gbk\"><title>t</title></head></html>"
            .getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("gbk", WebFetcher.charsetFromMeta(html));

        byte[] noMeta = "<html><body>x</body></html>".getBytes(StandardCharsets.ISO_8859_1);
        assertNull(WebFetcher.charsetFromMeta(noMeta));
    }

    /** 未知 charset 回落 UTF-8（宁可乱码也不抛，且能看出是乱码）。 */
    @Test
    void unknownCharset_fallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8, WebFetcher.charsetOrUtf8("不存在的字符集"));
        assertEquals(StandardCharsets.UTF_8, WebFetcher.charsetOrUtf8(null));
        assertEquals(Charset.forName("GBK"), WebFetcher.charsetOrUtf8("GBK"));
    }

    /** 完整链路：GBK 字节 → 按 charset 解码 → 中文正确（这是"不静默乱码"的验收）。 */
    @Test
    void gbkBytesDecodeToChinese() {
        byte[] gbk = "贵州茅台".getBytes(Charset.forName("GBK"));
        String decoded = new String(gbk, WebFetcher.charsetOrUtf8(
            WebFetcher.detectCharset("text/html; charset=GBK", gbk)));
        assertEquals("贵州茅台", decoded);
    }
}
