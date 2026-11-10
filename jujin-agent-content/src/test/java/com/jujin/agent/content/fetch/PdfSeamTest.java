package com.jujin.agent.content.docs;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PDF 接缝 —— 依赖未到位时的行为，与依赖到位后的行为，都要能验。
 *
 * <p>这组用例的价值：**证明接缝是真的**。用一个假实现跑通"PDF 能读"的完整路径，
 * 就意味着联网后只需把假实现换成 PDFBox 版本，其余代码不用动。
 */
class PdfSeamTest {

    private static final byte[] PDF_BYTES = {0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x37};

    /** 依赖未到位：显式降级，且**绝不给空正文**。 */
    @Test
    void unavailable_declinesExplicitly() {
        var ex = DocumentExtractor.extract("研报.pdf", PDF_BYTES);
        assertFalse(ex.supported());
        assertTrue(ex.note().contains("PDF"), ex.note());
        assertTrue(ex.note().contains("导出"), "要给可行动建议: " + ex.note());
        assertEquals("", ex.text());
    }

    @Test
    void unavailable_isNotListedAsSupported() {
        assertFalse(DocumentExtractor.isSupported("研报.pdf"));
        assertTrue(DocumentExtractor.isSupported("研报.md"));
    }

    /** 接缝通了：换成可用实现后，PDF 走完整抽取路径。 */
    @Test
    void available_extractsThroughSeam() {
        var fake = new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "贵州茅台 2024 年年报 营收增长"; }
            @Override public String unavailableReason() { return "unused"; }
        };

        var ex = DocumentExtractor.extract("年报.pdf", PDF_BYTES, fake);
        assertTrue(ex.supported());
        assertTrue(ex.text().contains("营收增长"));
        assertFalse(ex.truncated());
        assertTrue(DocumentExtractor.isSupported("年报.pdf", fake), "可用时 pdf 应算支持");
    }

    /** 扫描件/图片 PDF：解析成功但无文字 → 要**明说是 OCR 缺失**，不是"没内容"。 */
    @Test
    void availableButEmptyText_saysOcrMissing() {
        var fake = new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return "   "; }
            @Override public String unavailableReason() { return "unused"; }
        };
        var ex = DocumentExtractor.extract("扫描件.pdf", PDF_BYTES, fake);
        assertFalse(ex.supported());
        assertTrue(ex.note().contains("OCR"), ex.note());
    }

    /** 解析抛错 → 报错文本透出，同样不给空正文。 */
    @Test
    void availableButThrows_reportsReason() {
        var fake = new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) throws Exception {
                throw new IllegalStateException("加密 PDF");
            }
            @Override public String unavailableReason() { return "unused"; }
        };
        var ex = DocumentExtractor.extract("加密.pdf", PDF_BYTES, fake);
        assertFalse(ex.supported());
        assertTrue(ex.note().contains("加密 PDF"), ex.note());
    }

    /** 截断在 PDF 路径上同样生效。 */
    @Test
    void available_truncatesLongText() {
        String big = "字".repeat(DocumentExtractor.MAX_TEXT + 50);
        var fake = new PdfTextExtractor() {
            @Override public boolean available() { return true; }
            @Override public String extract(byte[] bytes) { return big; }
            @Override public String unavailableReason() { return "unused"; }
        };
        var ex = DocumentExtractor.extract("长.pdf", PDF_BYTES, fake);
        assertTrue(ex.supported());
        assertTrue(ex.truncated());
        assertEquals(DocumentExtractor.MAX_TEXT, ex.text().length());
    }

    /** 非 PDF 格式不受接缝影响。 */
    @Test
    void nonPdfUnaffectedBySeam() {
        var ex = DocumentExtractor.extract("a.md", "# 标题".getBytes(StandardCharsets.UTF_8));
        assertTrue(ex.supported());
    }
}
