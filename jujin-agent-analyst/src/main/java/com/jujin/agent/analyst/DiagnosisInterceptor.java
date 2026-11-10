package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.PipelineContract;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.freeway.flow.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SSE 事件的单点发射器 — 贡献式 {@link FlowInterceptor}
 * （bind 期成链，引擎加载后不可变）。
 *
 * <p>以两个钩子（{@link #onNodeStart} / {@link #onNodeEnd}）替代散落 15 个
 * 文件的 45 处 {@code emit()}，引擎对 DAG 每个节点各调用一次且恰一对。</p>
 *
 * <h3>失败探测</h3>
 * 节点失败时不直接推 error 事件，而是 {@code ctx.put("error_" + nodeId, msg)}
 * 锚点；{@code onNodeEnd} 检查该键并派发正规 error 事件。
 *
 * <h3>元数据解析</h3>
 * label/progress 一律读 {@code Node.title} 与 {@code Node.meta}（GraphSpec
 * 声明，含动态辩论/风险节点）— 无静态兜底表。
 */
public final class DiagnosisInterceptor implements FlowInterceptor {

    /* ── FlowInterceptor 实现 ──────────────────────────────────── */

    @Override
    public void onNodeStart(FlowContext ctx, Node node) {
        DiagnosisEvent.Listener listener = ctx.getAs(KEY.LISTENER);
        if (listener == null) return;
        if (isStructural(node)) return;

        String nodeId = node.id();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);
        listener.onEvent(DiagnosisEvent.start(nodeId, label, progress));
    }

    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        if (isStructural(node)) return;

        String nodeId = node.id();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);

        // ── PipelineContract 运行时校验（与有无监听器无关 — 旧实现随
        //  listener==null 早退，非 SSE 路径零校验，批量/回测盲区）
        // 校验接线：task 是节点一等字段（GraphSpec 从不把 task 放进 meta）—
        // 旧实现读 meta.task 恒 null，整层运行时契约校验静默失效。
        var task = node.task();
        if (task != null && task.isHandlerRef()) {
            PipelineContract.validateNode(ctx, task.description().substring(1));
        }

        DiagnosisEvent.Listener listener = ctx.getAs(KEY.LISTENER);
        if (listener == null) return;

        // Check for error stored by the node's catch block
        String errorMsg = ctx.getAs(KEY.error(nodeId));
        if (errorMsg != null) {
            listener.onEvent(DiagnosisEvent.error(nodeId, label, progress, errorMsg));
            return;
        }

        // Normal completion: read output from FlowContext
        String summary = NodeOutput.output(ctx, nodeId);
        String sentiment = NodeOutput.sentiment(ctx, nodeId);
        listener.onEvent(DiagnosisEvent.done(nodeId, label, progress,
            sentiment != null ? sentiment : "neutral",
            summary != null ? summary : ""));
    }

    /* ── Resolution helpers ─────────────────────────────────────── */

    /** Skip structural / gateway nodes — delegates to {@link PipelineContract#isStructural}. */
    private static boolean isStructural(Node node) {
        return PipelineContract.isStructural(node);
    }

    /** Resolve display label: prefer Node.title (from v2 GraphSpec), fallback to static map. */
    public static String resolveLabel(Node node) {
        // v2 图每个任务节点都带 meta.title；缺失时回退节点 id（曾经的静态
        // label map 是图 meta 的第二份真值源，已删 — 单源在 stock-diagnosis.json）。
        String title = node.title();
        return title != null && !title.isBlank() ? title : node.id();
    }

    /** Resolve progress: prefer Node.meta.progress (from v2 GraphSpec), fallback to static map. */
    public static int resolveProgress(Node node) {
        Object prog = node.meta("progress");
        if (prog != null) {
            try { return Integer.parseInt(prog.toString().strip()); } catch (NumberFormatException ignored) {}
        }
        return 60;
    }

    /**
     * Dynamic label resolution for debate/risk round nodes.
     * Used as fallback when Node.title is not set.
     */
}
