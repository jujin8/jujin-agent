package com.jujin.agent.content.docs;

/**
 * PDF 正文抽取的**接缝**。
 *
 * <p><b>现状</b>：{@link PdfBoxTextExtractor} 已实现生产路径（PDFBox 2.0.37，32MB / 200 页 /
 * 30s 超时；只抽嵌入文字，不 OCR）。扫描件由独立的 {@link PdfOcrExtractor} 降级接缝处理，
 * 当前绑占位实现；{@link #UNAVAILABLE} 保留给测试/离线装配。
 *
 * <p><b>两条实现路线曾同时可行（这个接口同时容纳它们）</b>：
 *
 * <table>
 *   <tr><th>路线</th><th>来源</th><th>要求</th><th>权衡</th></tr>
 *   <tr><td><b>PDFBox</b>（Java）</td><td>{@link PdfBoxTextExtractor}</td>
 *       <td>pom 加 `org.apache.pdfbox:pdfbox`（约 6MB）</td>
 *       <td>JIT 执行，快；纯 Java 无 shim（当前采用）</td></tr>
 *   <tr><td><b>pdfjs</b>（JS on GraalJS）</td><td>cindy `reviewPdfUtilityProcess`</td>
 *       <td>GraalJS 就位 + `pdfjs-dist` 包（约 1.6MB）+ 三个 shim</td>
 *       <td>复用 cindy 已验证的配置；但 stock JDK 上解释执行，大 PDF 慢</td></tr>
 * </table>
 *
 * <p><b>cindy 那条路线为什么真的能搬</b>：它的 `getDocument` 配置已经刻意关掉了全部
 * 浏览器/Node 依赖 —— {@code useWorkerFetch:false} / {@code useWasm:false} /
 * {@code isOffscreenCanvasSupported:false} / {@code isImageDecoderSupported:false} /
 * {@code disableFontFace:true} / {@code disableRange/Stream/AutoFetch}。
 * 也就是说**它只做文本抽取**，输入 {@code Uint8Array}、输出 {@code getTextContent()}。
 * 在 GraalJS 里需要补的只有三个 shim：{@code Promise}（自带）、{@code setTimeout}、
 * {@code structuredClone}；且三者都在我们的沙箱默认关闭集合之外，要**显式放行**。
 *
 * <p>所以接缝不是"只能等 PDFBox"：无论走哪条，都只需一个实现类 + 换绑一行。
 *
 * <p><b>三条安全约束（借自 cindy 的 pdfInspector 设计）</b>：PDF 属于**不可信输入**
 * （模型生成 / 用户投喂都可能畸形）。所以实现必须：
 * <ul>
 *   <li>限制页数（{@link #MAX_PAGES}）—— 500 页年报不能整本进内存</li>
 *   <li>有超时 —— 畸形 PDF 会让解析器卡住</li>
 *   <li>不在关键路径线程上跑 —— 解析失败/卡死不得拖住对话</li>
 * </ul>
 */
public interface PdfTextExtractor {

    /** 页数上限。 */
    int MAX_PAGES = 200;

    /** 实现是否可用（false 时上层应显式降级并说明原因）。 */
    boolean available();

    /**
     * 抽取正文。
     *
     * @param bytes PDF 原始字节
     * @return 抽取到的文本（可能为空，但 {@link #available()} 为 false 时不调用本方法）
     * @throws Exception 解析失败（畸形/加密/超限）
     */
    String extract(byte[] bytes) throws Exception;

    /** 不可用时的原因（给模型看的一句话）。 */
    String unavailableReason();

    /**
     * 默认实现：依赖未引入时使用。
     *
     * <p>**绝不返回空正文** —— 空正文会让模型断言"这份 PDF 里没有相关内容"，
     * 那比报错危险得多（看起来像结论）。
     */
    PdfTextExtractor UNAVAILABLE = new PdfTextExtractor() {
        @Override public boolean available() { return false; }

        @Override public String extract(byte[] bytes) {
            throw new UnsupportedOperationException(unavailableReason());
        }

        @Override public String unavailableReason() {
            return "PDF 抽取暂不可用（缺 Apache PDFBox 依赖）。请把 PDF 导出为 txt/md/html 后再投喂，"
                + "或直接把正文粘贴到对话里。";
        }
    };
}
