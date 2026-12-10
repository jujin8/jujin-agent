package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.contract.PipelineContract;

import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Pre-PM completeness gate — verifies all expected pipeline outputs
 * are present in FlowContext before the final decision.
 *
 * <p>Expected set is derived from the wiring contract itself —
 * {@link PipelineContract#pmInputKeys()} is exactly what the PM reads, so
 * "complete" means "PM has every declared input", not "a hand-maintained key
 * list happens to match". Missing keys are reported so the PM can adjust
 * confidence accordingly.
 */
public final class CompletenessGate {

    private static final Logger LOG = LoggerFactory.getLogger(CompletenessGate.class);

    /**
     * 拥有 {@code error_*} 锚点的节点标记 —— 与各调用点的 errorMarker 一致。
     *
     * <p><b>2026-11-11 补进七位分析师</b>：它们失败时也写 {@code error_analyst_xxx}
     * （{@code AnalystSupport} 统一写），但这份清单原先只列了推理类节点。后果是
     * "政策分析师被模型拒答、整维缺失"这件事**不会出现在完整性摘要里** ——
     * 端到端用拒答桩实跑时发现的：质量门如实算 6/7，PM 看到的"降级节点"却是空的。
     */
    private static final List<String> ERROR_MARKERS = buildMarkers();

    private static List<String> buildMarkers() {
        var markers = new ArrayList<>(List.of(
            "collect", "quality_gate", "neutral_debate", "observer", "manager",
            "stage_catalyst", "assumptions", "plan", "trader", "pm"));
        for (var a : com.jujin.agent.assess.core.RoleCatalog.STANDARD.analysts()) markers.add(a.id());
        return List.copyOf(markers);
    }

    public void check(FlowContext ctx) {
        String code = ctx.getAs(KEY.CODE);
        Set<String> expected = new java.util.HashSet<>(PipelineContract.pmInputKeys());
        // 模式感知：light/medium 不跑辩论/风险/中立/观察/催化，这些 key 缺失是
        // 执行裁剪 — 不计入缺失，否则每次 light 诊断都误报几十个缺失、完整度恒低。
        if (!"full".equals(ctx.<String>getAs(KEY.MODE))) {
            expected.removeAll(PipelineContract.fullOnlyKeys());
        }
        List<String> missing = new ArrayList<>();

        for (String key : expected) {
            if (ctx.get(key) == null) missing.add(key);
        }

        int present = expected.size() - missing.size();
        double completeness = expected.isEmpty() ? 100.0
            : present * 100.0 / expected.size();

        // 键非空 ≠ 内容有效：失败路径写的是短哨兵文本，但 error_* 锚点只在
        // 真破损时存在。锚点在此汇总，"101/101 但交易方案是失败文本"的洗白
        // 通道自此可见。
        List<String> degraded = new ArrayList<>();
        for (String marker : ERROR_MARKERS) {
            if (ctx.get(KEY.error(marker)) != null) degraded.add(marker);
        }

        String summary = String.format("管线完整性: %d/%d (%.0f%%)%s",
            present, expected.size(), completeness,
            degraded.isEmpty() ? "" : " · 降级: " + degraded.stream()
                .map(com.jujin.agent.assess.core.AnalystRole::shortName)
                .collect(java.util.stream.Collectors.joining(",")));
        String sentiment = !degraded.isEmpty() ? "neutral"
            : completeness >= 90 ? "bullish"
            : completeness >= 70 ? "neutral" : "bearish";
        NodeOutput.put(ctx, "completeness", summary, sentiment);

        if (!missing.isEmpty() || !degraded.isEmpty()) {
            LOG.warn("[{}] 管线信息缺失 {}/{}: {} 降级节点: {}", code, missing.size(),
                expected.size(), missing, degraded);
        } else {
            LOG.info("[{}] 管线信息完整 {}/{}", code, present, expected.size());
        }
    }
}
