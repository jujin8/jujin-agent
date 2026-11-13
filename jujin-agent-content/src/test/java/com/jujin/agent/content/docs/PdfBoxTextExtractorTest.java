package com.jujin.agent.content.docs;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** PDFBox 抽取的真文件测试：不是用假实现证明接缝，而是实际解析 PDF。 */
class PdfBoxTextExtractorTest {

    private final PdfBoxTextExtractor extractor = new PdfBoxTextExtractor();

    @Test
    void extractsEmbeddedTextWithPageMarkers() throws Exception {
        byte[] bytes = pdfWithPages("Hello PDF", "Second page");

        String text = extractor.extract(bytes);

        assertTrue(text.contains("Hello PDF"), text);
        assertTrue(text.contains("Second page"), text);
        assertTrue(text.contains("--- 第 1 页 ---"), text);
        assertTrue(text.contains("--- 第 2 页 ---"), text);
    }

    @Test
    void documentExtractorUsesPdfBoxWhenAvailable() throws Exception {
        byte[] bytes = pdfWithPages("Research body", "Risk note");

        var ex = DocumentExtractor.extract("研报.pdf", bytes, extractor);

        assertTrue(ex.supported(), ex.note());
        assertTrue(ex.text().contains("Research body"), ex.text());
        assertTrue(DocumentExtractor.isSupported("研报.pdf", extractor));
    }

    @Test
    void blankPdfYieldsEmptyTextSoCallerCanReportOcr() throws Exception {
        byte[] bytes = blankPdf();

        assertEquals("", extractor.extract(bytes),
            "只有页码标记不能算正文，否则扫描件会被误报为已读取");
        var ex = DocumentExtractor.extract("扫描件.pdf", bytes, extractor);
        assertFalse(ex.supported());
        assertTrue(ex.note().contains("OCR"), ex.note());
    }

    @Test
    void realBlankPdfFallsBackToOcr() throws Exception {
        var ocr = new PdfOcrExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "OCR body text"; }
            @Override public String unavailableReason() { return "unused"; }
        };

        var ex = DocumentExtractor.extract("扫描件.pdf", blankPdf(), extractor, ocr);

        assertTrue(ex.supported(), ex.note());
        assertTrue(ex.text().contains("OCR body text"), ex.text());
        assertTrue(ex.note().contains("OCR"), ex.note());
    }

    @Test
    void oversizedInputIsRejectedBeforeParsing() {
        var e = assertThrows(Exception.class,
            () -> extractor.extract(new byte[PdfBoxTextExtractor.MAX_BYTES + 1]));
        assertTrue(e.getMessage().contains("32MB"), e.getMessage());
    }

    @Test
    void nonPdfInputReportsParseFailure(){ 
        var e = assertThrows(Exception.class,
            () -> extractor.extract("not a pdf".getBytes(StandardCharsets.UTF_8)));
        assertTrue(e.getMessage() != null && !e.getMessage().isBlank());
    }

    private static byte[] pdfWithPages(String... texts) throws Exception {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (String text : texts) {
                var page = new PDPage();
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(72, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] blankPdf() throws Exception {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(out);
            return out.toByteArray();
        }
    }
}
