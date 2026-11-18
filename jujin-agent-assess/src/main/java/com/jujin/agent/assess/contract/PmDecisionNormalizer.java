package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.ConfidenceCalibrationService;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PM 输出的**唯一规范化入口**：解析 {@code llm_pm_*} → 数值兜底/clamp →
 * BUY 零仓降级 → 校准字段 → {@link PmOutput#commit}。
 *
 * <p>{@code AgentDiagnosis}（agent 主路径）与 {@code PmDecider}（图节点路径）此前
 * 逐字重复这套逻辑。任一边改了“BUY 零仓是否降级 / 仓位上限取谁 / 校准写哪几个 key”，
 * 同一模型输出在两条入口上就会给出不同结论 —— 而这种分叉不会报错。
 */
public final class PmDecisionNormalizer {

    private static final Logger LOG = LoggerFactory.getLogger(PmDecisionNormalizer.class);

    /** 规范化后的 PM 决策；校准与写 ctx 由 {@link #commit} 统一完成。 */
    public record Normalized(String decision, int confidence, int position, int maxPositionPct,
                             String reason, String risk, String exitPlan,
                             String stockholdersPlan, String invalidation) {}

    /**
     * @param style 生效风格（决定仓位上限，调用方负责解析请求风格/默认画像）
     * @param label 日志前缀（agent 主路径 vs 图节点路径，便于排查）
     */
    public static Normalized normalize(JsonObject d, InvestStyle style, String label) {
        String dec = NodeOutput.nv(d, KEY.LLM_PM_DECISION, "HOLD").toUpperCase();
        String reason = NodeOutput.nv(d, KEY.LLM_PM_REASONING, "");
        String risk = NodeOutput.nv(d, KEY.LLM_PM_RISK, "");
        String exitPlan = NodeOutput.nv(d, KEY.LLM_PM_EXIT_PLAN, "");
        String stockholdersPlan = NodeOutput.nv(d, KEY.LLM_PM_STOCKHOLDERS_PLAN, "");
        int confidence;
        int pos;
        try {
            confidence = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_CONFIDENCE, "50"));
            pos = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_POSITION, "0"));
        } catch (NumberFormatException e) {
            // LLM 输出 "50%"/"85.5" 等非整数时不让整条诊断在最后一步崩掉
            LOG.warn("{} PM 数值字段不可解析，回退 50/0：{}", label, e.getMessage());
            confidence = 50;
            pos = 0;
        }
        confidence = Math.max(0, Math.min(100, confidence));
        int maxPct = style.risk().maxPositionPct();
        if (pos > maxPct) {
            LOG.warn("{} PM position {}% exceeds philosophy limit {}% for {} — clamping",
                label, pos, maxPct, style.id());
        }
        pos = Math.max(0, Math.min(pos, maxPct));
        // 一致性护栏：BUY/OVERWEIGHT 却零仓位是 hedging 自相矛盾，降级为诚实的 HOLD。
        if (("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) && pos <= 0) {
            LOG.warn("{} PM {} with 0% position — hedging contradiction, downgraded to HOLD",
                label, dec);
            dec = "HOLD";
            reason = "[一致性降级：看多却零仓位，按纪律改判 HOLD] " + reason;
        }
        String invalidation = NodeOutput.nv(d, KEY.LLM_PM_INVALIDATION, "[]");
        return new Normalized(dec, confidence, pos, maxPct, reason, risk, exitPlan,
            stockholdersPlan, invalidation);
    }

    /** 写校准字段 + {@link PmOutput#commit}；两条入口共用，避免 ctx key 漏写。 */
    public static void commit(FlowContext ctx, Normalized n,
                              ConfidenceCalibrationService.Result calibrated) {
        ctx.put(KEY.PM_CONFIDENCE_RAW, String.valueOf(calibrated.raw()));
        ctx.put(KEY.PM_CONFIDENCE_CALIBRATED, String.valueOf(calibrated.calibrated()));
        ctx.put(KEY.PM_CALIBRATION_APPLIED, String.valueOf(calibrated.applied()));
        ctx.put(KEY.PM_CALIBRATION_SAMPLES, String.valueOf(calibrated.samples()));
        PmOutput.commit(ctx, n.decision(), String.valueOf(n.confidence()), n.reason(),
            n.position(), n.maxPositionPct(), n.risk(), n.exitPlan(), n.stockholdersPlan(),
            n.invalidation());
    }
}
