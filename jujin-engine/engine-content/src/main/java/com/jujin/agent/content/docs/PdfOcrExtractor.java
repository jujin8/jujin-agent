package com.jujin.agent.content.docs;

/**
 * 扫描件 PDF 的 OCR 降级接缝。
 *
 * <p>只在 {@link PdfTextExtractor} 抽不到嵌入文字（扫描件/纯图片 PDF）时调用。
 * 当前生产装配为 {@link #UNAVAILABLE}，由工具层明确告知“需要 OCR/视觉模型”，
 * 不把空文本当成“文件没内容”；后续接视觉模型时实现本接口即可。
 *
 * <p><b>实现约束</b>：PDF 是不可信输入，一次最多处理 {@link #MAX_PAGES} 页；
 * 有超时/隔离预算；只返回识别文本（可带页标记），识别空结果要由调用方明确报告，
 * 不能静默返回空串冒充“没有内容”。
 */
public interface PdfOcrExtractor {

    /** 一次 OCR 最多的页数（视觉调用按页计费，不能整本年报一次送）。 */
    int MAX_PAGES = 20;

    /** 实现是否可用；false 时不要调用 {@link #extract(byte[])}。 */
    boolean available();

    /**
     * 识别扫描件 PDF 的文字。
     *
     * @param pdfBytes PDF 原始字节
     * @return 识别文本（可空；空表示“识别了但没认出来”）
     * @throws Exception 渲染/模型调用失败
     */
    String extract(byte[] pdfBytes) throws Exception;

    /** 不可用原因（给模型看的一句话，含可行动替代路径）。 */
    String unavailableReason();

    /** 未接入视觉模型时的占位实现：显式降级，绝不假装识别。 */
    PdfOcrExtractor UNAVAILABLE = new PdfOcrExtractor() {
        @Override public boolean available() { return false; }

        @Override public String extract(byte[] pdfBytes) {
            throw new UnsupportedOperationException(unavailableReason());
        }

        @Override public String unavailableReason() {
            return "扫描件 PDF 需要 OCR/视觉模型，当前未配置。"
                + "请把 PDF 转成图片/文本，或接入视觉模型后实现 PdfOcrExtractor；"
                + "在接入前不会把这份 PDF 当作已读取正文。";
        }
    };
}
