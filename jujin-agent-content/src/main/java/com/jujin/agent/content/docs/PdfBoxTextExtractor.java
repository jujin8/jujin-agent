package com.jujin.agent.content.docs;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * PDF 正文抽取的 PDFBox 实现。
 *
 * <p>只抽 PDF **嵌入文字**，不做 OCR：扫描件/纯图片 PDF 会返回空串，由
 * {@link DocumentExtractor} 明确标注“需要 OCR”，不会伪装成“文件里没内容”。
 *
 * <p>PDF 是不可信输入，按 cindy 的 PDF 读取经验做三道边界：
 * 字节上限、页数上限、独立线程 + 超时；解析器卡死不能拖住对话线程。
 * 逐页输出 `--- 第 N 页 ---` 方便模型引用页码；只读前 {@link PdfTextExtractor#MAX_PAGES}
 * 页，并在正文前明示截断。
 */
public final class PdfBoxTextExtractor implements PdfTextExtractor {

    /** 与 cindy Read 的 PDF 输入上限一致（32MB）。 */
    static final int MAX_BYTES = 32 * 1024 * 1024;

    /** 单次解析超时；与 cindy maker-host 的 PDF 抽取预算一致。 */
    static final int TIMEOUT_SECONDS = 30;

    /** PDFTextStripper 的页尾/页首之外的页码标记（只用于判断“是否只有空页”）。 */
    private static final Pattern PAGE_MARKER =
        Pattern.compile("(?m)^--- 第 \\d+ 页 ---\\s*$");

    @Override public boolean available() {
        return true;
    }

    @Override public String unavailableReason() {
        return "PDF 抽取不可用（PDFBox 初始化失败）。";
    }

    @Override public String extract(byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0) return "";
        if (bytes.length > MAX_BYTES) {
            throw new IOException("PDF 超过 " + (MAX_BYTES / (1024 * 1024))
                + "MB 上限，未解析；请拆分 PDF 或先导出为文本。");
        }

        // 每次调用单独一个守护线程：解析超时/卡死不能污染共享线程池。
        var executor = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "pdfbox-extractor");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<String> future = executor.submit(() -> extractNow(bytes));
            try {
                return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new IOException("PDF 解析超时（>" + TIMEOUT_SECONDS + "s），请拆分或转换后再读。", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("PDF 解析被中断。", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception ex) throw ex;
                throw new IllegalStateException(cause == null ? e : cause);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static String extractNow(byte[] bytes) throws IOException {
        // PDFBox 3 移除了 PDDocument.load(...)；显式保留“只用临时文件”的旧内存策略。
        try (var doc = Loader.loadPDF(bytes, null, null, null,
                IOUtils.createTempFileOnlyStreamCache())) {
            if (doc.isEncrypted()) {
                throw new IOException("PDF 受密码保护，无法读取正文。请先解除密码后再投喂。");
            }
            int total = doc.getNumberOfPages();
            if (total <= 0) return "";

            int lastPage = Math.min(total, MAX_PAGES);
            var stripper = new PagedTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(lastPage);
            String text = stripper.getText(doc);

            // 只有页码标记/空白时视为“没有可提取文字”，交给上层报 OCR 缺失。
            String meaningful = PAGE_MARKER.matcher(text.replace("\f", "")).replaceAll("").strip();
            if (meaningful.isEmpty()) return "";

            if (total > lastPage) {
                text = "（PDF 共 " + total + " 页，当前只读取前 " + lastPage + " 页）\n\n" + text;
            }
            return text.strip();
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("PDF 解析失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    /** 逐页加 `--- 第 N 页 ---` 标记，便于模型引用页码。 */
    private static final class PagedTextStripper extends PDFTextStripper {
        PagedTextStripper() throws IOException {
            super();
        }

        @Override protected void writePageStart() throws IOException {
            getOutput().write("--- 第 " + getCurrentPageNo() + " 页 ---\n");
        }
    }
}
