package com.jujin.agent.assess.store;

import com.jujin.agent.assess.core.NodeLabels;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Graph;
import com.jujin.freeway.flow.Node;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 从 FlowContext 收集节点明细，以及本地/云端共用的 JSON 编解码。
 *
 * <p>持久化本身在 {@link NodeDetailStore}：本地是账户目录下的 JSON 文件，
 * cloud 是共享 Postgres。本类不再直接写盘，避免绕过端口。
 */
public final class NodeDetailCache {

    /** 缓存格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    private NodeDetailCache() {}

    /**
     * 按图定义序收集所有有输出的节点。
     *
     * <p>直接遍历图的节点定义序（collect → 分析师 → … → pm，LinkedHashMap
     * 保序），以节点 id 读 {@code <id>_summary}/{@code <id>_sentiment} — 与
     * NodeOutput/拦截器写入键同一真值源。旧实现从 savedKeys() 反推节点 id，
     * risk 系节点的全名键（risk_aggressive_0_summary）反推出图中不存在的
     * "risk_aggressive_0"，重放 label 退化为裸英文 id、前端分组丢失。
     */
    public static Map<String, NodeDetailStore.Detail> collect(FlowContext ctx, Graph graph) {
        var nodes = new LinkedHashMap<String, NodeDetailStore.Detail>();
        if (graph == null) return nodes;
        for (Node n : graph.nodes().values()) {
            String nodeId = n.id();
            String summary = NodeOutput.output(ctx, nodeId);
            if (summary == null || summary.isBlank()) continue; // 结构节点无输出
            String sentiment = NodeOutput.sentiment(ctx, nodeId);
            nodes.put(nodeId, new NodeDetailStore.Detail(
                NodeLabels.resolveLabel(n),
                NodeLabels.resolveProgress(n),
                sentiment != null ? sentiment : "neutral", summary));
        }
        return nodes;
    }

    /** 序列化为带版本头的 JSON；空明细返回 null（调用方不写空缓存）。 */
    public static String toJson(Map<String, NodeDetailStore.Detail> nodes) {
        if (nodes == null || nodes.isEmpty()) return null;
        var obj = JsonUtils.object();
        StoreFormat.putVersion(obj, FORMAT_VERSION);
        for (var e : nodes.entrySet()) {
            var nd = JsonUtils.object();
            nd.put("label", e.getValue().label());
            nd.put("progress", e.getValue().progress());
            nd.put("sentiment", e.getValue().sentiment());
            nd.put("summary", e.getValue().summary());
            obj.put(e.getKey(), nd);
        }
        return JsonUtils.stringify(obj);
    }

    /** 解析 JSON；格式版本高于代码、空内容或坏 JSON 都返回 null（缓存未命中）。 */
    public static Map<String, NodeDetailStore.Detail> fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonObject obj = JsonUtils.parseObject(json);
            if (obj == null) return null;
            if (StoreFormat.readVersion(obj) > FORMAT_VERSION) return null;
            var out = new LinkedHashMap<String, NodeDetailStore.Detail>();
            for (String nodeId : obj.keySet()) {
                if (StoreFormat.VERSION_KEY.equals(nodeId)) continue;
                JsonObject nd = obj.getObject(nodeId);
                if (nd == null) continue;
                String label = nd.getString("label");
                String summary = nd.getString("summary");
                if (summary == null) summary = "";
                String sentiment = nd.getString("sentiment");
                if (sentiment == null) sentiment = "neutral";
                int progress = 60;
                Object p = nd.get("progress");
                if (p != null) {
                    try { progress = Integer.parseInt(p.toString()); } catch (NumberFormatException ignored) {}
                }
                out.put(nodeId, new NodeDetailStore.Detail(
                    label != null ? label : nodeId, progress, sentiment, summary));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 文件名净化：style/mode 来自查询参数，防 "../" 等路径段。 */
    public static String sanitize(String v) {
        return v.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /** 账户目录（本地实现用）。 */
    public static String accountDir(String accountId) {
        return StoragePaths.accountDiagnosisNodeCache(accountId);
    }
}
