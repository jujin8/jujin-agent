package com.jujin.agent.strategy;

import java.util.List;

/**
 * 评分共享工具 — 情绪评分 + 流动性评分。
 * 与 TechScoreUtil 互补，确保回测和实时评分用同一套逻辑。
 *
 * <p>基本面评分已由 {@link FactorEngine#computeFundamentals} 替代，
 * 不再使用本类的文本解析路径。
 */
public final class ScoreUtils {

    private ScoreUtils() {}

    /**
     * 情绪评分 (0-100, 基准 50)。
     * 输入为新闻标题+摘要列表，通过关键词匹配判断正负。
     */
    public static double scoreSentiment(List<String> news) {
        if (news == null || news.isEmpty()) return 50;

        double score = 50;
        int total = news.size();
        int positive = 0, negative = 0;

        for (String item : news) {
            String lower = item.toLowerCase();
            if (containsAny(lower, "涨停", "大涨", "突破", "利好", "增长", "盈利", "中标", "合同", "创新高"))
                positive++;
            if (containsAny(lower, "跌停", "大跌", "亏损", "利空", "减持", "违规", "处罚", "立案", "风险"))
                negative++;
        }

        // 新闻热度
        if (total >= 10) score += 15;
        else if (total >= 5) score += 10;
        else if (total >= 2) score += 5;

        // 情感倾向
        double posRatio = total > 0 ? (double) positive / total : 0;
        double negRatio = total > 0 ? (double) negative / total : 0;
        if (posRatio > 0.5) score += 20;
        else if (posRatio > 0.3) score += 10;
        else if (posRatio > 0.1) score += 3;
        if (negRatio > 0.3) score -= 15;
        else if (negRatio > 0.1) score -= 5;

        return clamp(score);
    }

    // ═══════════════════════════════════════════════════════════
    // 工具（从 BatchScoreEngine 移出）
    // ═══════════════════════════════════════════════════════════


    static boolean containsAny(String text, String... keywords) {
        for (var kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    /**
     * 流动性评分 (0-100, 基准 50)，使用默认阈值。
     */

    /**
     * 流动性评分 (0-100, 基准 50)。
     * 基于成交量变化率作为换手率的代理。
     *
     * @param liquidityFloor 缩量地板阈值 (默认 0.3, 低于此值扣流动性)
     */


    static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }
}
