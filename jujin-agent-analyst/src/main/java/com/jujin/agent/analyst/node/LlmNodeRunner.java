package com.jujin.agent.analyst.node;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.analyst.llm.LlmClient;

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
