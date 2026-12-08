package com.jujin.agent.abilities.document;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.content.docs.PdfBoxTextExtractor;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 投喂链路：不带 name 列举 → 带 name 读取 → 物化 → 可被 doc_search 检索。 */
class DocumentAbilityTest {

    private static com.jujin.agent.runtime.tool.AbilityContext ctx(AccountContext account) {
        return new com.jujin.agent.runtime.tool.AbilityContext(
            account.accountId(), account.accountName(), account.defaultMarket().name(),
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP, () -> false);
    }

    private static ToolRegistry reg(Path homeDir, AccountContext account) {
        var r = new ToolRegistry();
        r.registerAll(new DocumentAbility(LocalContentStores.inbox(homeDir), LocalContentStores.documents(homeDir)).toolsFor(ctx(account)));;
        return r;
    }

    /** 生产装配：注入 PDFBox 抽取器。 */
    private static ToolRegistry regWithPdf(Path homeDir, AccountContext account) {
        var r = new ToolRegistry();
        r.registerAll(new DocumentAbility(LocalContentStores.inbox(homeDir), LocalContentStores.documents(homeDir),
            new PdfBoxTextExtractor()).toolsFor(ctx(account)));;
        return r;
    }

    private static ToolRegistry regWithPdfAndOcr(Path homeDir, AccountContext account) {
        var r = new ToolRegistry();
        var ocr = new com.jujin.agent.content.docs.PdfOcrExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "OCR body text"; }
            @Override public String unavailableReason() { return "unused"; }
        };
        r.registerAll(new DocumentAbility(LocalContentStores.inbox(homeDir), LocalContentStores.documents(homeDir),
            new PdfBoxTextExtractor(), ocr).toolsFor(ctx(account)));;
        return r;
    }

    private static byte[] blankPdf() throws Exception {
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument();
             var out = new ByteArrayOutputStream()) {
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] pdfWithText(String text) throws Exception {
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument();
             var out = new ByteArrayOutputStream()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            doc.addPage(page);
            try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                    org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 700);
                cs.showText(text);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void emptyInbox_saysSo(@TempDir Path homeDir) {
        String out = reg(homeDir, AccountContext.local()).invoke("read_document", Map.of()).text();
        assertTrue(out.contains("空的"), out);
    }

    @Test
    void listShowsFilesAndFlagsUnsupportedFormats(@TempDir Path homeDir) throws Exception {
        var inbox = LocalContentStores.inbox(homeDir);
        inbox.put(AccountContext.LOCAL_ID, "研报.md", "内容".getBytes(StandardCharsets.UTF_8));
        inbox.put(AccountContext.LOCAL_ID, "年报.pdf", new byte[]{0x25, 0x50});

        String out = reg(homeDir, AccountContext.local()).invoke("read_document", Map.of()).text();
        assertTrue(out.contains("研报.md"), out);
        assertTrue(out.contains("年报.pdf"), out);
        assertTrue(out.contains("格式暂不支持"), "不支持的要标出来: " + out);
    }

    @Test
    void readDocument_returnsTextAndMaterializes(@TempDir Path homeDir) throws Exception {
        LocalContentStores.inbox(homeDir).put(AccountContext.LOCAL_ID, "研报.md",
            "# 某券商研报\n硅料价格有望见底".getBytes(StandardCharsets.UTF_8));

        var tools = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.OK, tools.invoke("read_document", Map.of("name", "研报.md")).status());
        String out = tools.invoke("read_document", Map.of("name", "研报.md")).text();

        assertTrue(out.contains("硅料价格有望见底"), out);
        assertTrue(out.contains("字符数"), out);
        assertTrue(out.contains("来源：UPLOAD:"), "要给出可复核锚点: " + out);

        // 物化后能被本地检索找到（投喂变成资产）
        var docs = LocalContentStores.documents(homeDir);
        var search = new com.jujin.agent.content.docs.DocSearchStore(docs);
        var r = search.search("local", "硅料", 5, null, null, null);
        assertEquals(1, r.hits().size(), "投喂内容应进入本地语料");
    }

    /** 注入 PDFBox 后，read_document 真正读取文本型 PDF。 */
    @Test
    void readDocument_readsTextPdfWithPdfBox(@TempDir Path homeDir) throws Exception {
        LocalContentStores.inbox(homeDir).put(AccountContext.LOCAL_ID, "研报.pdf",
            pdfWithText("PDF body text"));

        var tools = regWithPdf(homeDir, AccountContext.local());
        String list = tools.invoke("read_document", Map.of()).text();
        assertFalse(list.contains("格式暂不支持"), "PDFBox 到位后 PDF 应算支持: " + list);

        assertEquals(ToolStatus.OK,
            tools.invoke("read_document", Map.of("name", "研报.pdf")).status());
        String out = tools.invoke("read_document", Map.of("name", "研报.pdf")).text();
        assertTrue(out.contains("PDF body text"), out);
        assertTrue(out.contains("--- 第 1 页 ---"), out);
        assertTrue(out.contains("字符数"), out);
    }

    /** 扫描件：PDFBox 无文字 → OCR 降级成功，并明确标注识别质量。 */
    @Test
    void readDocument_scannedPdfFallsBackToOcr(@TempDir Path homeDir) throws Exception {
        LocalContentStores.inbox(homeDir).put(AccountContext.LOCAL_ID, "扫描件.pdf", blankPdf());

        var tools = regWithPdfAndOcr(homeDir, AccountContext.local());
        assertEquals(ToolStatus.OK,
            tools.invoke("read_document", Map.of("name", "扫描件.pdf")).status());
        String out = tools.invoke("read_document", Map.of("name", "扫描件.pdf")).text();

        assertTrue(out.contains("OCR body text"), out);
        assertTrue(out.contains("说明："), out);
        assertTrue(out.contains("OCR"), out);
    }

    /** 默认（未注入）仍显式降级：不得返回空正文（模型会以为文件没内容）。 */
    @Test
    void readDocument_pdfExplicitAndNoEmptyBody(@TempDir Path homeDir) throws Exception {
        LocalContentStores.inbox(homeDir).put(AccountContext.LOCAL_ID, "研报.pdf", new byte[]{0x25, 0x50, 0x44, 0x46});

        var r = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.FAILED, r.invoke("read_document", Map.of("name", "研报.pdf")).status());
        String out = r.invoke("read_document", Map.of("name", "研报.pdf")).text();

        assertTrue(out.contains("无法读取"), out);
        assertTrue(out.contains("PDF"), out);
        assertTrue(out.contains("导出"), "要给可行动建议: " + out);
    }

    @Test
    void readDocument_missingFile_hintsListInbox(@TempDir Path homeDir) {
        var r = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.FAILED, r.invoke("read_document", Map.of("name", "不存在.md")).status());
        String out = r.invoke("read_document", Map.of("name", "不存在.md")).text();
        assertTrue(out.contains("没有这个文件"), out);
        assertTrue(out.contains("不传 name"), "要提示先列举: " + out);
    }

    @Test
    void readDocument_rejectsPathTraversal(@TempDir Path homeDir) {
        String out = reg(homeDir, AccountContext.local())
            .invoke("read_document", Map.of("name", "../../etc/passwd")).text();
        assertTrue(out.contains("不得包含"), out);
    }
}
