package com.jujin.agent.analyst;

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

    private static final Path DIR = StoragePaths.ROOT.resolve(StoragePaths.STORE_DIAGNOSIS_NODE_CACHE);

    private NodeDetailCache() {}

    /** 节点明细：label/progress 用于前端展示，sentiment/summary 为节点内容。 */
    public record NodeDetail(String label, int progress, String sentiment, String summary) {}

    /**
     * 从 FlowContext 收集全部节点输出并保存。
     * 节点顺序与 DiagnosisCheckpoint.savedKeys() 一致（collect → 分析师 → … → pm）。
     */
    public static void save(FlowContext ctx, Graph graph, String code, Market market,
                            String style, String mode, LocalDate date) {
        try {
            var nodes = new LinkedHashMap<String, NodeDetail>();
            for (String key : DiagnosisCheckpoint.savedKeys()) {
                if (!key.endsWith("_summary")) continue;
                String nodeId = key.substring(0, key.length() - "_summary".length());
                String summary = ctx.getAs(key);
                if (summary == null || summary.isBlank()) continue;
                String sentiment = ctx.getAs(nodeId + "_sentiment");
                int progress = 60;
                String label = nodeId;
                if (graph != null) {
                    Node n = graph.getNodes().get(nodeId);
                    if (n != null) {
                        if (n.getTitle() != null && !n.getTitle().isBlank()) label = n.getTitle();
                        progress = DiagnosisInterceptor.resolveProgress(n);
                    }
                }
                nodes.put(nodeId, new NodeDetail(label, progress,
                    sentiment != null ? sentiment : "neutral", summary));
            }
            if (nodes.isEmpty()) return;
            Files.createDirectories(DIR);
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
            Files.writeString(file(market, code, date, style, mode), JsonUtils.stringify(obj));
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
        // mode 入文件名：light 与 full 的节点明细不同，必须隔离
        String m = (mode == null || mode.isBlank()) ? "full" : mode;
        return DIR.resolve(market.name() + "_" + code + "_" + date + "_" + m + "_" + style + ".json");
    }
}
