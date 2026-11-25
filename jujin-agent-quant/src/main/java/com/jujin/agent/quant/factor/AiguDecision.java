package com.jujin.agent.quant.factor;

import java.util.List;

/**
 * 艾古规则引擎的单股决策。
 *
 * @param action        BUY / AVOID / WATCH / NONE
 * @param channel       触发的规则通道
 * @param strength      信号强度（0-100，启发式，不是概率）
 * @param reason        为什么
 * @param invalidation  什么情况会让该判断失效
 * @param exitExisting  R1 等信号要求已有仓位退出；AVOID 不一定等于卖出
 * @param stopLoss      买入建议的严格止损价；无止损为 NaN
 */
public record AiguDecision(
        AiguAction action,
        AiguChannel channel,
        double strength,
        String reason,
        List<String> invalidation,
        boolean exitExisting,
        double stopLoss
) {
    public AiguDecision {
        reason = reason == null ? "" : reason;
        invalidation = invalidation == null ? List.of() : List.copyOf(invalidation);
    }

    public boolean hasStopLoss() {
        return Double.isFinite(stopLoss);
    }
}
