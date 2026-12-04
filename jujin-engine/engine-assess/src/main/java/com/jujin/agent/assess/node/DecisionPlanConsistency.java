package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 决策与计划/交易方案的最后一致性收口。
 *
 * <p>计划节点和交易方案节点在 PM 之前运行，它们不知道最终方向。若 PM 最后给出
 * HOLD/0 或 SELL 等非建仓决策，原始计划里的“分批建仓/买入”就会和最终决策矛盾。
 * 这里按最终决策重写计划文本：只有 BUY/OVERWEIGHT 且新仓目标 > 0 才保留可执行计划；
 * 其余情况只保留触发/失效条件，不再输出建仓动作。
 */
public final class DecisionPlanConsistency {

    public record Plans(String investmentPlan, String tradingPlan) { }

    private DecisionPlanConsistency() { }

    public static Plans settle(Decision decision, BigDecimal position,
                               String investmentPlan, String tradingPlan,
                               String invalidation, String exitPlan) {
        boolean build = (decision == Decision.BUY || decision == Decision.OVERWEIGHT)
            && position != null && position.signum() > 0;
        if (build) {
            return new Plans(investmentPlan == null ? "" : investmentPlan,
                tradingPlan == null ? "" : tradingPlan);
        }

        String triggers = triggers(invalidation, exitPlan);
        String action = decision == null ? "HOLD" : decision.name();
        String plan = "当前结论 " + action + "（新仓目标 0%）：不建仓。\n\n"
            + "后续触发条件：\n" + triggers;
        String trade = "当前结论 " + action + "（新仓目标 0%）：不执行买入或建仓；\n"
            + "仅在以下触发条件满足后重新评估：\n" + triggers;
        return new Plans(plan, trade);
    }

    private static String triggers(String invalidation, String exitPlan) {
        var lines = new ArrayList<String>();
        try {
            var arr = JsonUtils.parseArray(invalidation == null ? "[]" : invalidation);
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    JsonObject item = arr.getObject(i);
                    if (item == null) continue;
                    String kind = item.getString("kind");
                    String value = item.getString("value");
                    String window = item.getString("window");
                    String why = item.getString("why");
                    StringBuilder line = new StringBuilder("- ");
                    line.append(kindLabel(kind)).append(' ').append(value == null ? "未给出" : value);
                    if (window != null && !window.isBlank()) line.append("（").append(window).append("）");
                    if (why != null && !why.isBlank()) line.append("：").append(why);
                    lines.add(line.toString());
                }
            }
        } catch (RuntimeException ignored) {
            // 旧数据/坏 JSON：仍不输出可执行建仓动作，下面给通用条件。
        }
        if (lines.isEmpty()) {
            lines.add("- 暂未给出结构化触发条件；等待估值或业绩出现明确安全边际后再评估。");
        }
        if (exitPlan != null && !exitPlan.isBlank()) {
            lines.add("- 退出/失效约束：" + exitPlan);
        }
        return String.join("\n", lines);
    }

    private static String kindLabel(String kind) {
        return switch (kind == null ? "" : kind) {
            case "price_below" -> "价格跌破";
            case "price_above" -> "价格突破";
            case "event" -> "事件";
            case "metric" -> "指标";
            default -> "条件";
        };
    }
}
