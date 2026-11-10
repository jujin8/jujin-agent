package com.jujin.agent.storage.port;


import java.util.Locale;

/**
 * 一条决策的**方向**：{@code +1} 看涨、{@code -1} 看跌、{@code 0} 无方向。
 *
 * <h2>为什么需要这一份</h2>
 * "涨了算不算对"这个判断原本散在三个地方各写一份 switch：
 * {@code PmProfile}（PM 胜率）、{@code ConfidenceCalibrator}（分桶命中率）、
 * {@code LedgerStats}（账本统计）。三份立刻分叉了：前两份认
 * {@code ADD/加仓/买入}（**库里永远不会出现的取值**），却不认
 * {@code OVERWEIGHT}/{@code UNDERWEIGHT}（**真实写入的就这两个**）——
 * 于是"加重仓"的判断被当成"无方向"排除在所有方向统计之外，
 * 同一条账本在两条统计线上给出不同胜率。
 *
 * <h3>取值来源（写侧只有这两个）</h3>
 * <ul>
 *   <li>诊断：{@code DiagnosisResult.Decision} 的五值
 *       {@code BUY / OVERWEIGHT / HOLD / UNDERWEIGHT / SELL}</li>
 *   <li>回测：{@code BacktestLedgerWriter} 的 {@code BUY / SELL}</li>
 * </ul>
 * 历史别名（{@code ADD / REDUCE / 加仓 / 减仓 / 买入 / 卖出 / 清仓}）一并认下：
 * 老账本里可能有，认它们的成本只是几行 case。
 *
 * <p>没有方向就没有可证伪的判断（{@code HOLD}、未知值）——调用方必须把 0 当作
 * "不参与胜率/校准"，而不是"猜错"。
 */
public final class DecisionDirection {

    private DecisionDirection() { }

    /**
     * 方向：{@code BUY/OVERWEIGHT} → +1，{@code SELL/UNDERWEIGHT} → -1，其余 → 0。
     *
     * @param decision 决策动作（大小写不敏感，允许 null）
     */
    public static int of(String decision) {
        if (decision == null) return 0;
        return switch (decision.toUpperCase(Locale.ROOT)) {
            case "BUY", "OVERWEIGHT", "ADD", "加仓", "买入" -> 1;
            case "SELL", "UNDERWEIGHT", "REDUCE", "减仓", "卖出", "清仓" -> -1;
            default -> 0;
        };
    }

    /** 这条判断是否"兑现了"：{@code ret} 是在它自己的方向上赚到的。 */
    public static boolean hit(String decision, double retAtHorizon) {
        int dir = of(decision);
        return dir > 0 ? retAtHorizon > 0 : dir < 0 && retAtHorizon < 0;
    }
}
