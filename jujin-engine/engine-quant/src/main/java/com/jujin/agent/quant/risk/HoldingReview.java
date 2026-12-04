package com.jujin.agent.quant.risk;

import java.util.ArrayList;
import java.util.List;

/**
 * 持仓体检的**一致性判定** —— 纯函数，把"权重"与"诊断结论"放在一起看。
 *
 * <p><b>为什么这是组合视角才能看见的东西</b>：单票诊断只会说"这票该卖"，
 * 但它不知道你压了 35% 仓位在上面。反过来"该买"的票如果只占 2%，问题也不在票上，
 * 在配置上。这类矛盾**两只眼睛分开看都看不见**。
 *
 * <p><b>只用 light 档</b>：一次体检最多 5 只 × 12 次调用 = 60 次 LLM 调用，
 * 已经是"重"操作；full 档会到 135 次，那不是体检，那是研究。
 *
 * <p>判定分三级：{@code HIGH}（必须处理）/ {@code MEDIUM}（需要判断）/ {@code INFO}（只是提示）。
 */
public final class HoldingReview {

    /** 一条持仓的诊断输入。 */
    public record Holding(String code, String name, double weight,
                          String decision, Double confidence, Double suggestedPositionPct) {}

    /** 一条发现。 */
    public record Finding(String code, Severity severity, String what, String why, String todo) {}

    public enum Severity { HIGH, MEDIUM, INFO }

    /** 阈值（集中在这里，便于一处调整）。 */
    public static final double HEAVY_WEIGHT = 0.20;
    public static final double LIGHT_WEIGHT = 0.05;
    public static final double LOW_CONFIDENCE = 60;
    public static final double HIGH_CONFIDENCE = 70;
    /** 建议仓位与实际权重的最小有意义差距（百分点）。 */
    public static final double SUGGESTION_GAP_PCT = 15;

    private HoldingReview() {}

    /**
     * 逐条比对权重与诊断。
     *
     * @param holdings 持仓（含权重与诊断结论）
     * @param cashPct  现金占比（判断"空仓等什么"）
     */
    public static List<Finding> evaluate(List<Holding> holdings, double cashPct) {
        var out = new ArrayList<Finding>();
        if (holdings == null || holdings.isEmpty()) {
            return List.of(new Finding("", Severity.INFO, "没有持仓",
                "组合里没有可体检的持仓", "先用 portfolio_risk 看整体，或补充持仓"));
        }

        boolean anyBullish = false, allHold = true;

        for (var h : holdings) {
            String decision = h.decision() == null ? "UNKNOWN" : h.decision().toUpperCase();
            boolean bearish = decision.equals("SELL") || decision.equals("UNDERWEIGHT");
            boolean bullish = decision.equals("BUY") || decision.equals("OVERWEIGHT");
            if (bullish) anyBullish = true;
            if (!decision.equals("HOLD")) allHold = false;

            // 1) 重仓看空 —— 最该处理的一类
            if (h.weight() >= HEAVY_WEIGHT && bearish) {
                out.add(new Finding(h.code(), Severity.HIGH,
                    String.format("%s 占 %.1f%% 仓位，但诊断结论是 %s", label(h), h.weight() * 100, decision),
                    "重仓 + 看空：这不是「要不要卖」的问题，是「为什么还拿着」的问题",
                    "先确认诊断依据是否与你的持有理由冲突；若冲突，减仓优先于等反弹"));
            }

            // 2) 重仓但没把握
            if (h.weight() >= HEAVY_WEIGHT && h.confidence() != null && h.confidence() < LOW_CONFIDENCE) {
                out.add(new Finding(h.code(), Severity.MEDIUM,
                    String.format("%s 占 %.1f%% 仓位，诊断置信度仅 %.0f%%",
                        label(h), h.weight() * 100, h.confidence()),
                    "仓位重但依据弱 —— 信心不足的仓位最容易被情绪左右",
                    "补一次 depth=full 深挖，或把仓位降到与把握程度匹配"));
            }

            // 3) 轻仓看多 —— 机会或被忽略
            if (h.weight() <= LIGHT_WEIGHT && bullish
                && h.confidence() != null && h.confidence() >= HIGH_CONFIDENCE) {
                out.add(new Finding(h.code(), Severity.INFO,
                    String.format("%s 仅占 %.1f%%，诊断 %s（置信度 %.0f%%）",
                        label(h), h.weight() * 100, decision, h.confidence()),
                    "看多但仓位很轻 —— 可能是「看好却没下手」",
                    "如果这是主动选择（试探仓），保持；如果是漏了，考虑分批加"));
            }

            // 4) 建议仓位与实际权重的差距
            if (h.suggestedPositionPct() != null && h.suggestedPositionPct() > 0) {
                double gap = h.suggestedPositionPct() - h.weight() * 100;
                if (Math.abs(gap) >= SUGGESTION_GAP_PCT) {
                    out.add(new Finding(h.code(), Severity.MEDIUM,
                        String.format("%s 实际占 %.1f%%，诊断建议 %.0f%%（差 %+.0f 个百分点）",
                            label(h), h.weight() * 100, h.suggestedPositionPct(), gap),
                        "你的配置与自己的诊断结论不一致",
                        gap > 0 ? "诊断认为该更重 —— 为什么没加？是资金约束还是犹豫？"
                                : "诊断认为该更轻 —— 是什么让你还拿着这么多？"));
                }
            }
        }

        // 5) 全是 HOLD —— 组合缺乏主张
        if (allHold && holdings.size() >= 3) {
            out.add(new Finding("", Severity.INFO,
                "全部 " + holdings.size() + " 只持仓的诊断结论都是 HOLD",
                "一堆「都可以」的持仓，通常意味着当时是凑出来的，不是选出来的",
                "挑 1–2 只做 depth=full，把「可以」变成「要」或「不要」"));
        }

        // 6) 高现金 + 无看多 —— 在等什么
        if (cashPct >= 0.5 && !anyBullish) {
            out.add(new Finding("", Severity.MEDIUM,
                String.format("现金占 %.0f%%，且没有任何持仓给出看多结论", cashPct * 100),
                "空仓本身是立场，但它需要一个理由",
                "如果是在等更好的价格，写下触发条件；否则现金也在承担机会成本"));
        }

        return out;
    }

    /**
     * 体检摘要（一句话结论，给用户先看结论）。
     */
    public static String summary(List<Finding> findings, int holdingsCount) {
        long high = findings.stream().filter(f -> f.severity() == Severity.HIGH).count();
        long medium = findings.stream().filter(f -> f.severity() == Severity.MEDIUM).count();
        if (holdingsCount == 0) return "没有持仓，无从体检。";
        if (high > 0) {
            return String.format("体检了 %d 只：%d 条必须处理、%d 条需要判断。"
                + "最要紧的是 HIGH 项 —— 它们指向仓位与结论的正面冲突。", holdingsCount, high, medium);
        }
        if (medium > 0) {
            return String.format("体检了 %d 只：没有必须处理的冲突，%d 条需要你自己判断。",
                holdingsCount, medium);
        }
        return String.format("体检了 %d 只：仓位与结论一致，没有明显冲突。", holdingsCount);
    }

    /** 按严重度排序（HIGH → MEDIUM → INFO），同级保持输入顺序。 */
    public static List<Finding> sorted(List<Finding> findings) {
        var out = new ArrayList<>(findings);
        out.sort((a, b) -> Integer.compare(rank(a.severity()), rank(b.severity())));
        return out;
    }

    private static int rank(Severity s) {
        return switch (s) {
            case HIGH -> 0;
            case MEDIUM -> 1;
            case INFO -> 2;
        };
    }

    private static String label(Holding h) {
        return h.name() == null || h.name().isBlank() ? h.code() : h.name() + "（" + h.code() + "）";
    }
}
