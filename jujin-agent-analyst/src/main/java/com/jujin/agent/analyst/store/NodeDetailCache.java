package com.jujin.agent.analyst.store;

import com.jujin.agent.analyst.DiagnosisInterceptor;

import com.jujin.agent.analyst.NodeOutput;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Graph;
import com.jujin.freeway.flow.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 诊断节点明细缓存：保存一次诊断中所有节点的输出
 * （collect / 7 位分析师 / quality_gate / manager / 辩论 / plan / trader / 风险辩论 / pm 的
 * summary + sentiment + label + progress）。
 *
 * <p>缓存命中时前端可以重放全部节点内容（过程展示），而不是只看到最终结果。
 * 文件按 股票 × 日期 × investStyle 区分——诊断策略可能改变，节点明细（尤其下游节点）
 * 随策略不同，必须按策略隔离。
 *
 * <p>文件：{@code store/diagnosis/node-cache/{MARKET}_{code}_{yyyyMMdd}_{style}.json}
 * 顶层 {@code "v": 1} 记录格式版本。
 */
public final class NodeDetailCache {

    private static final Logger LOG = LoggerFactory.getLogger(NodeDetailCache.class);

    /** 缓存格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    /** 惰性求值：
     * 布局在启动期才安装（{ StoragePaths.install}），静态初始化时拿到的会是默认根。 */
    private static Path dir() { return StoragePaths.home().resolve(StoragePaths.STORE_DIAGNOSIS_NODE_CACHE); }

    private NodeDetailCache() {}

    /** 节点明细：label/progress 用于前端展示，sentiment/summary 为节点内容。 */
    public record NodeDetail(String label, int progress, String sentiment, String summary) {}

    /**
     * 从 FlowContext 收集全部节点输出并保存。
     *
     * <p>直接遍历图的节点定义序（collect → 分析师 → … → pm，LinkedHashMap
     * 保序），以节点 id 读 {@code <id>_summary}/{@code <id>_sentiment} — 与
     * NodeOutput/拦截器写入键同一真值源。旧实现从 savedKeys() 反推节点 id，
     * risk 系节点的全名键（risk_aggressive_0_summary）反推出图中不存在的
     * "risk_aggressive_0"，重放 label 退化为裸英文 id、前端分组丢失。
     */
    public static void save(FlowContext ctx, Graph graph, String code, Market market,
                            String style, String mode, LocalDate date) {
        if (graph == null) return;
        try {
            var nodes = new LinkedHashMap<String, NodeDetail>();
            for (Node n : graph.nodes().values()) {
                String nodeId = n.id();
                String summary = NodeOutput.output(ctx, nodeId);
                if (summary == null || summary.isBlank()) continue; // 结构节点无输出
                String sentiment = NodeOutput.sentiment(ctx, nodeId);
                nodes.put(nodeId, new NodeDetail(
                    DiagnosisInterceptor.resolveLabel(n),
                    DiagnosisInterceptor.resolveProgress(n),
                    sentiment != null ? sentiment : "neutral", summary));
            }
            if (nodes.isEmpty()) return;
            Files.createDirectories(dir());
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
            com.jujin.agent.data.AtomicFile.writeString(file(market, code, date, style, mode), JsonUtils.stringify(obj));
        } catch (IOException e) {
            LOG.warn("NodeDetailCache save failed {} {}: {}", code, style, e.getMessage());
        }
    }

    /** 读取节点明细（保序），无缓存返回 null。 */
    public static Map<String, NodeDetail> load(String code, Market market, String style, String mode, LocalDate date) {
        try {
            Path f = file(market, code, date, style, mode);
            if (!Files.exists(f)) return null;
            JsonObject obj = JsonUtils.parseObject(Files.readString(f));
            if (obj == null) return null;
            if (StoreFormat.readVersion(obj) > FORMAT_VERSION) {
                LOG.warn("NodeDetailCache {}: 格式 v{} > 代码 v{}，按未命中处理", f.getFileName(),
                    StoreFormat.readVersion(obj), FORMAT_VERSION);
                return null;
            }
            var out = new LinkedHashMap<String, NodeDetail>();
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
                if (p != null) { try { progress = Integer.parseInt(p.toString()); } catch (NumberFormatException ignored) {} }
                out.put(nodeId, new NodeDetail(
                    label != null ? label : nodeId,
                    progress, sentiment, summary));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            LOG.debug("NodeDetailCache load miss {} {} {}: {}", code, style, date, e.getMessage());
            return null;
        }
    }

    /** 是否存在节点明细缓存。 */
    public static boolean exists(String code, Market market, String style, String mode, LocalDate date) {
        return Files.exists(file(market, code, date, style, mode));
    }

    private static Path file(Market market, String code, LocalDate date, String style, String mode) {
        // mode 入文件名：light 与 full 的节点明细不同，必须隔离。
        // style/mode 来自查询参数 — 与 AnalystCache 同款净化，防 "../" 等注入路径段。
        String m = sanitize((mode == null || mode.isBlank()) ? "full" : mode);
        return dir().resolve(market.name() + "_" + code + "_" + date + "_" + m + "_"
            + sanitize(style == null || style.isBlank() ? "value" : style) + ".json");
    }

    private static String sanitize(String v) {
        return v.replaceAll("[^A-Za-z0-9_.-]", "_");
    }
}
