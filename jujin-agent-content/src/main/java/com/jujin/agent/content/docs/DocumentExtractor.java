package com.jujin.agent.content.docs;

import org.jsoup.Jsoup;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 文档抽取 —— 把"用户投喂的文件"变成能喂模型的文本。
 *
 * <p><b>格式支持现状（如实记录）</b>：
 * <table>
 *   <tr><th>格式</th><th>支持</th><th>说明</th></tr>
 *   <tr><td>txt / md / csv / json</td><td>✅</td><td>纯文本，走 charset 容错解码</td></tr>
 *   <tr><td>html / htm</td><td>✅</td><td>jsoup 抽正文与标题</td></tr>
 *   <tr><td><b>pdf</b></td><td>✅（注入 PDFBox 时）</td><td>先抽嵌入文字；无文字时走 {@link PdfOcrExtractor} OCR 降级；OCR 未配置/识别为空都显式说明，不返回空正文</td></tr>
 *   <tr><td>docx / xlsx</td><td>❌ 显式降级</td><td>需 POI（约 10MB），建议先导出 PDF/文本</td></tr>
 * </table>
 *
 * <p><b>为什么降级要说出来</b>：投喂一份 PDF 却得到空文本，模型会断言"这份文件里没有相关内容" ——
 * 这比报错危险得多。所以不支持时返回 {@code supported=false} 与原因，由工具层如实转达。
 */
public final class DocumentExtractor {

    /** 输出文本上限（喂模型用）。 */
    public static final int MAX_TEXT = 200_000;

    /**
     * 抽取结果。
     *
     * @param supported 该格式是否已支持
     * @param text      抽取出的正文（不支持时为空）
     * @param title     标题（html 有 head 时；否则文件名）
     * @param charset   实际使用的字符集
     * @param truncated 是否被截断（**显式**）
     * @param note      不支持/降级的原因（支持且正常时为 null）
     */
    public record Extracted(boolean supported, String text, String title, String charset,
                            boolean truncated, String note) {}

    private DocumentExtractor() {}

    /**
     * 按文件名推断格式并抽取。
     *
     * @param fileName 文件名（用于取扩展名与默认标题）
     * @param bytes    文件内容
     */
    public static Extracted extract(String fileName, byte[] bytes) {
        return extract(fileName, bytes, PdfTextExtractor.UNAVAILABLE, PdfOcrExtractor.UNAVAILABLE);
    }

    /**
     * 带 PDF 抽取器的重载 —— 依赖到位后由容器注入真实实现。
     */
    public static Extracted extract(String fileName, byte[] bytes, PdfTextExtractor pdf) {
        return extract(fileName, bytes, pdf, PdfOcrExtractor.UNAVAILABLE);
    }

    /**
     * 带 PDF 文字抽取 + OCR 降级的完整重载。
     *
     * <p>PDFBox 抽不到文字时再调用 OCR；OCR 未配置、识别为空或失败都要显式说明，
     * 不能把扫描件当成“没有内容”。
     */
    public static Extracted extract(String fileName, byte[] bytes, PdfTextExtractor pdf,
                                    PdfOcrExtractor ocr) {
        String ext = InboxStore.extensionOf(fileName);
        byte[] body = bytes == null ? new byte[0] : bytes;

        switch (ext) {
            case "txt", "md", "markdown", "csv", "json", "log" -> {
                var decoded = decodePlainText(body);
                return finish(decoded.text(), fileName, decoded.charset(), decoded.note());
            }
            case "html", "htm" -> {
                Charset cs = Charsets.charsetOrUtf8(Charsets.detectCharset("", body));
                String raw = new String(body, cs);
                var doc = Jsoup.parse(raw);
                String title = doc.title() == null || doc.title().isBlank() ? fileName : doc.title();
                String text = doc.body() != null ? doc.body().text() : doc.text();
                return finish(text, title, cs, null);
            }
            case "pdf" -> {
                var extractor = pdf == null ? PdfTextExtractor.UNAVAILABLE : pdf;
                if (!extractor.available()) {
                    // 显式降级：绝不给空正文
                    return new Extracted(false, "", fileName, "", false,
                        extractor.unavailableReason());
                }
                String text;
                try {
                    text = extractor.extract(body);
                } catch (Exception e) {
                    return new Extracted(false, "", fileName, "", false,
                        "PDF 解析失败：" + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                }
                if (text != null && !text.isBlank()) {
                    return finish(text, fileName, java.nio.charset.StandardCharsets.UTF_8, null);
                }

                // 扫描件/纯图片：PDFBox 没文字，进入 OCR 降级
                var ocrExtractor = ocr == null ? PdfOcrExtractor.UNAVAILABLE : ocr;
                if (!ocrExtractor.available()) {
                    return new Extracted(false, "", fileName, "", false,
                        "PDF 没有可提取文字（可能是扫描件/纯图片）。"
                            + ocrExtractor.unavailableReason());
                }
                try {
                    String recognized = ocrExtractor.extract(body);
                    if (recognized == null || recognized.isBlank()) {
                        return new Extracted(false, "", fileName, "", false,
                            "OCR 已执行但没有识别出文字。请换更清晰的扫描件，"
                                + "或把关键页转成图片/文本后再投喂。");
                    }
                    // OCR 有误差：成功也要把质量提示带回给模型
                    return finish(recognized, fileName, java.nio.charset.StandardCharsets.UTF_8,
                        "本 PDF 没有嵌入文字，以下内容由 OCR/视觉模型识别，"
                            + "可能有错字、漏行或版式误差；引用数字/结论前请核对原页。");
                } catch (Exception e) {
                    return new Extracted(false, "", fileName, "", false,
                        "PDF 的 OCR 降级失败：" + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                }
            }
            case "docx", "doc", "xlsx", "xls", "ppt", "pptx" -> {
                return new Extracted(false, "", fileName, "", false,
                    "Office 文档抽取暂不可用（需 POI 依赖）。请导出为 PDF/txt/md 后再投喂。");
            }
            case "" -> {
                return new Extracted(false, "", fileName, "", false,
                    "无法判断文件类型（没有扩展名）。请改成 .txt/.md/.csv/.html 后再试。");
            }
            default -> {
                return new Extracted(false, "", fileName, "", false,
                    "不支持的格式 ." + ext + "。支持：txt / md / csv / json / html"
                        + "（pdf 需 PDFBox 抽取器；office 暂不可用，请先转换）。");
            }
        }
    }

    /** 纯文本解码结果。 */
    private record Decoded(String text, Charset charset, String note) {}

    /**
     * 纯文本解码 —— 没有 Content-Type、没有 meta 时的兜底。
     *
     * <p>UTF-8 解出替换字符（U+FFFD）就说明猜错了：A 股投喂的公告/导出文件常见 GBK/GB2312。
     * 此时用 GBK 重解，取"替换字符更少"的那个；两者都烂则保留 UTF-8 并**明确标注可能乱码**
     * （让模型知道"这段文字可能不可靠"，而不是把乱码当事实分析）。
     */
    static Decoded decodePlainText(byte[] body) {
        var utf8 = new String(body, StandardCharsets.UTF_8);
        if (utf8.indexOf('\uFFFD') < 0) {
            return new Decoded(utf8, StandardCharsets.UTF_8, null);
        }
        String gbkText;
        try {
            gbkText = new String(body, Charset.forName("GBK"));
        } catch (RuntimeException e) {
            return new Decoded(utf8, StandardCharsets.UTF_8, "文本可能乱码（UTF-8 解码失败且无 GBK 支持）");
        }
        int utf8Bad = countReplacement(utf8);
        int gbkBad = countReplacement(gbkText);
        if (gbkBad < utf8Bad) {
            return new Decoded(gbkText, Charset.forName("GBK"), null);
        }
        return new Decoded(utf8, StandardCharsets.UTF_8,
            "文本可能乱码（UTF-8 与 GBK 都无法干净解码）");
    }

    private static int countReplacement(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\uFFFD') n++;
        return n;
    }

    private static Extracted finish(String text, String title, Charset cs, String note) {
        String t = text == null ? "" : text.replace("\r\n", "\n");
        boolean truncated = t.length() > MAX_TEXT;
        if (truncated) t = t.substring(0, MAX_TEXT);
        return new Extracted(true, t, title, cs.name(), truncated, note);
    }

    /** 是否为可抽取格式（供 read_document 列举时提示哪些能读）。PDF 取决于抽取器是否可用。 */
    public static boolean isSupported(String fileName) {
        return isSupported(fileName, PdfTextExtractor.UNAVAILABLE);
    }

    public static boolean isSupported(String fileName, PdfTextExtractor pdf) {
        String ext = InboxStore.extensionOf(fileName).toLowerCase(Locale.ROOT);
        return switch (ext) {
            case "txt", "md", "markdown", "csv", "json", "log", "html", "htm" -> true;
            case "pdf" -> pdf != null && pdf.available();
            default -> false;
        };
    }
}
