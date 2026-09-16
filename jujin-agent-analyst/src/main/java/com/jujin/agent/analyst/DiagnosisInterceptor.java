package com.jujin.agent.analyst;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.freeway.flow.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Centralized SSE event emitter via Freeway 1.3.1 {@link FlowInterceptor}.
 *
 * <p>Replaces the 45 scattered {@code emit()} call sites across 15 files with
 * two hook points — {@link #onNodeStart} and {@link #onNodeEnd} — that the
 * engine calls for every node in the DAG.
 *
 * <h3>Error detection</h3>
 * When a node fails, it stores {@code ctx.put("error_" + nodeId, message)}
 * instead of calling {@code emit.error()}. The interceptor checks for this key
 * in {@code onNodeEnd} and emits a proper error event.
 *
 * <h3>Metadata resolution</h3>
 * Labels and progress values are read from {@code Node.title} and
 * {@code Node.meta} when available (set via GraphSpec). Static maps
 * provide fallbacks for dynamic nodes (debate/risk rounds) and backward
 * compatibility.
 */
public final class DiagnosisInterceptor implements FlowInterceptor {

    /* ── Fallback label map ────────────────────────────────────── */



    /* ── Fallback progress map ─────────────────────────────────── */



    /* ── FlowInterceptor implementation ────────────────────────── */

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
        if (task != null && task.isMarkerRef()) {
            for (String marker : task.markerNames()) {
                PipelineContract.validateNode(ctx, marker);
            }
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
