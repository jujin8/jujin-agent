package com.jujin.agent.quant.factor;

/**
 * R1 的**选股端**策略：只决定"这只票今天能不能买"，不参与卖出。
 *
 * <p><b>2026-11-26 B 决策：退出端回归基线。</b>两窗口归因显示 R1 退出的净效果
 * 被组合路径主导——旧版完整 R1 在 2022 赢 33pp、2024 输 14.8pp；融合版（浮盈
 * 锁利减半 + 确认退出加趋势门）反过来，2022 输 26pp、2024 赢 5.6pp。两版都没有
 * 通过 minimax，且直接受 R1 影响的股票贡献接近中性，主要差异来自半仓不释放槽位、
 * 现金闲置和随后的选股路径变化。因此 R1 只保留选股端的 NO_BUY，卖出完全交给
 * 既有的移动止盈 / 阶梯止盈 / 空头逆击 / 放量下跌 / 路线图 / AIGU 反转。
 *
 * <p>矩阵：
 * <ul>
 *   <li>无 R1：ALLOW；</li>
 *   <li>R1 单独：WARN，不硬禁买（全局 R1 买入否决曾 9/12 起点回退）；</li>
 *   <li>R1 + 供给/长上影：NO_BUY。</li>
 * </ul>
 *
 * <p>本类只做单股判定，不读库、不选股、不下单。
 */
public final class AiguR1Policy {

    private AiguR1Policy() {}

    public enum Action {
        /** 无 R1，正常参与选股。 */
        ALLOW,
        /** R1 单独：风险提示，不硬禁买。 */
        WARN,
        /** R1 + 供给/长上影：禁止新买。 */
        NO_BUY
    }

    public record Decision(Action action, String reason, boolean blockBuy) {
        static Decision of(Action action, String reason) {
            return new Decision(action, reason, action == Action.NO_BUY);
        }
    }

    /** 选股端判定：只回答"今天能不能买"。 */
    public static Decision screen(AiguAssessment a) {
        if (a == null) return Decision.of(Action.ALLOW, "无评估");
        var s = a.signals();
        if (!s.r1BearishCongestion().active()) {
            return Decision.of(Action.ALLOW, "R1 未触发");
        }
        boolean confirmed = s.supplyVeto().active() || s.intradayVeto().active();
        if (confirmed) {
            return Decision.of(Action.NO_BUY,
                "R1 + 供给/长上影确认，禁止新买：" + s.r1BearishCongestion().reason());
        }
        return Decision.of(Action.WARN,
            "R1 单独风险提示：不硬禁买，仅提示不加仓，" + s.r1BearishCongestion().reason());
    }
}
