package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 通用 LLM 节点执行辅助 — 被 {@code core:plan} / {@code core:trader} / {@code core:pm}
 * 等 DAG 节点共享。替代 AnalyseGraph 中原有的私有 {@code callLlmNode} 方法。
 *
 * <p>职责：日志 + LLM 调用 + 异常处理 + 错误写入。
 */
public final class LlmNodeRunner {

    /**
     * 流式预览配置：把哪个字段的正文当"正在写的话"推给前端。
     *
     * @param field    要预览的 JSON 字段（如 {@code llm_pm_reasoning}）
     * @param node     事件里的节点名（与 {@code DiagnosisInterceptor} 一致）
     * @param label    事件里给人看的名字（如"最终决策"）
     * @param progress 沿用该节点在 DAG 里的进度值，避免增量事件把进度条拉回去
     */
    public record StreamPreview(String field, String node, String label, int progress) { }

    private static final Logger LOG = LoggerFactory.getLogger(LlmNodeRunner.class);

    private LlmNodeRunner() {}

    /**
     * 执行一次 LLM 节点调用。
     *
     * @param ctx          FlowContext
     * @param nodeName     节点中文名（日志用）
     * @param llm          LLM 客户端
     * @param prompt       系统提示
     * @param inputSupplier 输入文本提供器
     * @param errorOutput  错误时回退写入
     * @param errorMarker  error key 后缀（如 "plan" → "{@code error_plan}"）
     * @return LLM 返回的 JSON，失败时 null
     */
    /**
     * 同上，但**顺便把正文流给前端**（只在有 listener 时生效）。
     *
     * <h2>两条退路，与经理那条一致</h2>
     * <ul>
     *   <li>流式调用在**还没吐字**前失败 → 退回非流式重问一次（吐过字就不能重来，会重复）；</li>
     *   <li>流式返回空正文（网关把 {@code stream:true} 当普通请求）→ 同样退回。</li>
     * </ul>
     * 没有这两条，一个不支持 SSE 的网关会让这个节点整个失败 —— 而流式只是"锦上添花"。
     */
    public static JsonObject call(FlowContext ctx, String nodeName, LlmClient llm,
                                  String prompt, Supplier<String> inputSupplier,
                                  Consumer<String> errorOutput, String errorMarker,
                                  StreamPreview preview) {
        var listener = preview == null ? null : ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (listener == null) {
            return call(ctx, nodeName, llm, prompt, inputSupplier, errorOutput, errorMarker);
        }
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("{} starting for {}（流式预览 {}）", nodeName, code, preview.field());
        var extract = new com.jujin.agent.assess.core.StreamFieldPreview(preview.field());
        var pending = new StringBuilder();
        Consumer<String> sink = text -> {
            extract.feed(text, pending::append);
            boolean flush = pending.length() >= 24 || pending.indexOf("。") >= 0
                || extract.finished();
            if (!flush || pending.length() == 0) return;
            listener.onEvent(DiagnosisEvent.delta(preview.node(), preview.label(),
                preview.progress(), pending.toString()));
            pending.setLength(0);
        };
        final boolean[] emitted = {false};
        Consumer<String> counting = text -> {
            if (text != null && !text.isEmpty()) emitted[0] = true;
            sink.accept(text);
        };
        try {
            JsonObject result;
            try {
                result = llm.chatStructuredStream(prompt, inputSupplier.get(), counting);
            } catch (java.io.IOException streamFailure) {
                if (emitted[0]) throw streamFailure;
                LOG.warn("{} 流式失败（尚未吐字），退回非流式：{}", nodeName, streamFailure.getMessage());
                result = llm.chatStructured(prompt, inputSupplier.get());
            }
            if (result == null) {
                errorOutput.accept(nodeName + "生成失败: LLM returned null");
                ctx.put(KEY.error(errorMarker), "LLM returned null");
                throw new Exception("LLM returned null");
            }
            LOG.info("{} done for {} ({} ms)", nodeName, code, System.currentTimeMillis() - t0);
            return result;
        } catch (Exception e) {
            String msg = nodeName + "生成失败: " + e.getMessage();
            LOG.error("{} failed for {}: {}", nodeName, code, e.getMessage(), e);
            errorOutput.accept(msg);
            ctx.put(KEY.error(errorMarker), e.getMessage());
            ctx.stop();
            return null;
        }
    }

    public static JsonObject call(FlowContext ctx, String nodeName, LlmClient llm,
                                   String prompt, Supplier<String> inputSupplier,
                                   Consumer<String> errorOutput,
                                   String errorMarker) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("{} starting for {}", nodeName, code);
        try {
            var result = llm.chatStructured(prompt, inputSupplier.get());
            if (result == null) {
                errorOutput.accept(nodeName + "生成失败: LLM returned null");
                ctx.put(KEY.error(errorMarker), "LLM returned null");
                throw new Exception("LLM returned null");
            }
            LOG.info("{} done for {} ({} ms)", nodeName, code, System.currentTimeMillis() - t0);
            return result;
        } catch (Exception e) {
            String msg = nodeName + "生成失败: " + e.getMessage();
            LOG.error("{} failed for {}: {}", nodeName, code, e.getMessage(), e);
            errorOutput.accept(msg);
            ctx.put(KEY.error(errorMarker), e.getMessage());
            ctx.stop();
            return null;
        }
    }
}
