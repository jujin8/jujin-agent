package com.jujin.agent.data.web;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.data.account.AccountStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 投喂箱 + 文档抽取 —— "给 agent 一份研报让它分析"这条路的地基。
 *
 * <p>两处最危险的错：**文件名当路径用**（沙箱失效）与**不支持时返回空正文**
 * （模型会断言"文件里没有相关内容"，比报错危险得多）。
 */
class InboxAndExtractorTest {

    // ── 文件名消毒 ──────────────────────────────────────────

    @Test
    void sanitize_stripsPathKeepsName() {
        assertEquals("研报.md", InboxStore.sanitize("研报.md"));
        assertEquals("x.pdf", InboxStore.sanitize("/tmp/foo/x.pdf"), "取最后一段");
        assertEquals("y.txt", InboxStore.sanitize("C:\\docs\\y.txt"), "Windows 路径同样处理");
        assertEquals("z.csv", InboxStore.sanitize("  z.csv  "), "去首尾空白");
    }

    @Test
    void sanitize_rejectsTraversalAndBadNames() {
        for (String bad : new String[]{"../secret", "a/../../b", "..", "", "   ", ".", "a\u0000b"}) {
            assertThrows(RuntimeException.class, () -> InboxStore.sanitize(bad),
                "应拒绝: " + bad);
        }
    }

    @Test
    void sanitize_rejectsOverlongName() {
        assertThrows(IllegalArgumentException.class,
            () -> InboxStore.sanitize("x".repeat(201) + ".txt"));
    }

    // ── 投喂与列举 ──────────────────────────────────────────

    @Test
    void putAndList_perAccountIsolated(@TempDir Path homeDir) throws Exception {
        var accounts = new AccountStore(homeDir);
        var inbox = new InboxStore(homeDir);

        inbox.put(AccountContext.LOCAL_ID, "研报.md", "# 标题\n正文".getBytes(StandardCharsets.UTF_8));

        var local = inbox.list(AccountContext.LOCAL_ID);
        assertEquals(1, local.size());
        assertEquals("研报.md", local.get(0).name());
        assertEquals("md", local.get(0).extension());

        accounts.create("family", "家人账户", Market.CN);
        assertTrue(inbox.list("family").isEmpty(), "另一账户看不到 local 的投喂");
        assertTrue(Files.exists(homeDir.resolve(
            StoragePaths.accountPath(AccountContext.LOCAL_ID, "inbox")).resolve("研报.md")));
    }

    @Test
    void put_rejectsOversizeAndEmpty(@TempDir Path homeDir) {
        var inbox = new InboxStore(homeDir);
        assertThrows(java.io.IOException.class,
            () -> inbox.put(AccountContext.LOCAL_ID, "big.txt", new byte[(int) InboxStore.MAX_FILE_BYTES + 1]));
        assertThrows(java.io.IOException.class,
            () -> inbox.put(AccountContext.LOCAL_ID, "empty.txt", new byte[0]));
    }

    @Test
    void resolve_rejectsMissingAndTraversal(@TempDir Path homeDir) {
        var inbox = new InboxStore(homeDir);
        assertThrows(IllegalArgumentException.class,
            () -> inbox.resolve(AccountContext.LOCAL_ID, "nope.txt"));
        assertThrows(IllegalArgumentException.class,
            () -> inbox.resolve(AccountContext.LOCAL_ID, "../etc/passwd"));
    }

    /** 二进制安全：字节原样落盘（PDF 不能经字符串往返）。 */
    @Test
    void put_preservesBinaryBytes(@TempDir Path homeDir) throws Exception {
        var inbox = new InboxStore(homeDir);
        byte[] raw = new byte[]{0x25, 0x50, 0x44, 0x46, (byte) 0xFF, 0x00, 0x10};  // %PDF + 高位字节
        inbox.put(AccountContext.LOCAL_ID, "x.pdf", raw);

        byte[] back = Files.readAllBytes(inbox.resolve(AccountContext.LOCAL_ID, "x.pdf"));
        assertArrayEquals(raw, back, "二进制必须逐字节保真");
    }

    // ── 抽取 ────────────────────────────────────────────────

    @Test
    void extract_plainTextWithUtf8() {
        var ex = DocumentExtractor.extract("a.md", "# 标题\n正文".getBytes(StandardCharsets.UTF_8));
        assertTrue(ex.supported());
        assertTrue(ex.text().contains("标题"));
        assertFalse(ex.truncated());
    }

    /** GBK 文本按 charset 正确解码（A 股投喂常见）。 */
    @Test
    void extract_gbkText() {
        byte[] gbk = "贵州茅台公告".getBytes(Charset.forName("GBK"));
        var ex = DocumentExtractor.extract("公告.txt", gbk);
        assertTrue(ex.supported());
        assertEquals("贵州茅台公告", ex.text());
    }

    @Test
    void extract_html_takesTitleAndBodyText() {
        String html = "<html><head><title>某研报</title></head><body><p>正文内容</p></body></html>";
        var ex = DocumentExtractor.extract("r.html", html.getBytes(StandardCharsets.UTF_8));
        assertTrue(ex.supported());
        assertEquals("某研报", ex.title());
        assertTrue(ex.text().contains("正文内容"));
    }

    /** **PDF 必须显式降级**：返回空正文会让模型断言"文件里没内容"。 */
    @Test
    void extract_pdf_explicitlyUnsupported() {
        var ex = DocumentExtractor.extract("研报.pdf", new byte[]{0x25, 0x50, 0x44, 0x46});
        assertFalse(ex.supported());
        assertNotNull(ex.note());
        assertTrue(ex.note().contains("PDF"), ex.note());
        assertTrue(ex.note().contains("导出"), "要给可行动建议: " + ex.note());
        assertEquals("", ex.text(), "不支持时不得给出空正文以外的内容");
    }

    @Test
    void extract_office_explicitlyUnsupported() {
        var ex = DocumentExtractor.extract("财报.xlsx", new byte[]{1, 2, 3});
        assertFalse(ex.supported());
        assertTrue(ex.note().contains("Office"), ex.note());
    }

    @Test
    void extract_unknownExtension_explicitlyUnsupported() {
        assertFalse(DocumentExtractor.extract("data.bin", new byte[]{1}).supported());
        assertFalse(DocumentExtractor.extract("noext", new byte[]{1}).supported());
    }

    /** 超长截断必须显式标记。 */
    @Test
    void extract_truncatesExplicitly() {
        byte[] big = new byte[DocumentExtractor.MAX_TEXT + 100];
        java.util.Arrays.fill(big, (byte) 'a');
        var ex = DocumentExtractor.extract("big.txt", big);
        assertTrue(ex.supported());
        assertTrue(ex.truncated(), "截断标记必须为真");
        assertEquals(DocumentExtractor.MAX_TEXT, ex.text().length());
    }

    @Test
    void isSupported_matchesExtractor() {
        assertTrue(DocumentExtractor.isSupported("a.md"));
        assertTrue(DocumentExtractor.isSupported("a.HTML"));
        assertFalse(DocumentExtractor.isSupported("a.pdf"));
        assertFalse(DocumentExtractor.isSupported("a.docx"));
    }
}
