package com.jujin.agent.assess.core;

import com.jujin.freeway.flow.Node;

/**
 * DAG 节点的**展示标签与进度**解析 —— 纯函数，只依赖 {@link Node}。
 *
 * <p>为什么单独放一层：这两个方法既被图执行侧（{@code DiagnosisInterceptor} 打点）用，
 * 也被存储侧（{@code NodeDetailCache} 落盘节点明细）用。放在任何一侧都会让另一侧反向依赖，
 * 形成 {@code node ↔ store} 的包级环；放在 core 则两边都只是向下依赖。
 */
public final class NodeLabels {

    private NodeLabels() { }

    /** 标签优先取节点自身 title（v2 GraphSpec 的 meta.title），缺失回退节点 id。 */
    public static String resolveLabel(Node node) {
        String title = node.title();
        return title != null && !title.isBlank() ? title : node.id();
    }

    /** 进度优先取节点 meta.progress，缺失按 60 兜底。 */
    public static int resolveProgress(Node node) {
        Object prog = node.metadata("progress");
        if (prog != null) {
            try { return Integer.parseInt(prog.toString().strip()); } catch (NumberFormatException ignored) { }
        }
        return 60;
    }
}
