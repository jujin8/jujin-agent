package com.jujin.agent.content.docs;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** PDF 文字抽取 → 扫描件 OCR 降级的完整接缝。 */
class PdfOcrSeamTest {

    private static final byte[] PDF_BYTES = {0x25, 0x50, 0x44, 0x46};

    private static PdfTextExtractor noText() {
        return new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "   "; }
            @Override public String unavailableReason() { return "unused"; }
        };
    }

    private static PdfOcrExtractor ocr(String text) {
        return new PdfOcrExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return text; }
            @Override public String unavailableReason() { return "unused"; }
        };
    }

    @Test
    void blankTextFallsBackToOcr() {
        var ex = DocumentExtractor.extract("扫描.pdf", PDF_BYTES, noText(), ocr("OCR 识别正文"));

        assertTrue(ex.supported(), ex.note());
        assertTrue(ex.text().contains("OCR 识别正文"), ex.text());
        assertTrue(ex.note().contains("OCR"), ex.note());
    }

    @Test
    void ocrUnavailableSaysVisionModelNeeded() {
        var ex = DocumentExtractor.extract("扫描.pdf", PDF_BYTES, noText(),
            PdfOcrExtractor.UNAVAILABLE);

        assertFalse(ex.supported());
        assertTrue(ex.note().contains("OCR"), ex.note());
        assertTrue(ex.note().contains("视觉模型"), ex.note());
    }

    @Test
    void ocrEmptyIsNotTreatedAsRead() {
        var ex = DocumentExtractor.extract("扫描.pdf", PDF_BYTES, noText(), ocr("  "));

        assertFalse(ex.supported());
        assertTrue(ex.note().contains("OCR 已执行"), ex.note());
    }

    @Test
    void ocrFailureReportsReason() {
        var failing = new PdfOcrExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) throws Exception {
                throw new IllegalStateException("vision timeout");
            }
            @Override public String unavailableReason() { return "unused"; }
        };
        var ex = DocumentExtractor.extract("扫描.pdf", PDF_BYTES, noText(), failing);

        assertFalse(ex.supported());
        assertTrue(ex.note().contains("OCR 降级失败"), ex.note());
        assertTrue(ex.note().contains("vision timeout"), ex.note());
    }

    @Test
    void textPdfDoesNotCallOcr() {
        var textPdf = new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "embedded text"; }
            @Override public String unavailableReason() { return "unused"; }
        };
        var called = new boolean[]{false};
        var mustNotRun = new PdfOcrExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) {
                called[0] = true;
                return "ocr text";
            }
            @Override public String unavailableReason() { return "unused"; }
        };

        var ex = DocumentExtractor.extract("文本.pdf", PDF_BYTES, textPdf, mustNotRun);

        assertTrue(ex.supported());
        assertFalse(called[0], "有嵌入文字时不应调用 OCR");
        assertNull(ex.note());
    }
}
