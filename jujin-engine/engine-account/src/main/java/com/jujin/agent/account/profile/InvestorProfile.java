package com.jujin.agent.account.profile;

import com.jujin.agent.storage.MarketTime;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 投资者画像 - 记录用户投资偏好和风险承受能力
 *
 * <p>通过ProfileGuidanceAgent引导用户完成画像构建，用于个性化推荐和风险控制。
 */
public record InvestorProfile(
    String userId,
    RiskTolerance riskTolerance,
    InvestmentHorizon horizon,
    InvestmentStyle style,
    BigDecimal totalCapital,       // 总资金（万元）
    BigDecimal maxSinglePosition,  // 单笔最大投资（万元）
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {

    /**
     * 风险承受能力
     */
    public enum RiskTolerance {
        CONSERVATIVE("保守型", "追求稳定，不愿承受本金损失"),
        BALANCED("稳健型", "接受适度风险，追求稳健增长"),
        AGGRESSIVE("进取型", "追求高收益，能承受较大波动");

        private final String label;
        private final String description;

        RiskTolerance(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    /**
     * 投资期限
     */
    public enum InvestmentHorizon {
        SHORT_TERM("短期", "<1年", "快速获利"),
        MEDIUM_TERM("中期", "1-3年", "稳健增长"),
        LONG_TERM("长期", ">3年", "价值投资");

        private final String label;
        private final String duration;
        private final String goal;

        InvestmentHorizon(String label, String duration, String goal) {
            this.label = label;
            this.duration = duration;
            this.goal = goal;
        }

        public String label() { return label; }
        public String duration() { return duration; }
        public String goal() { return goal; }
    }

    /**
     * 投资风格
     */
    public enum InvestmentStyle {
        VALUE("价值投资", "低估值、高分红、长期持有"),
        GROWTH("成长投资", "高成长、强趋势、灵活操作"),
        TREND("趋势", "强趋势、动量、顺势而为");

        private final String label;
        private final String description;

        InvestmentStyle(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    /**
     * 创建默认画像（保守型、长期、价值投资、100万）
     */
    public static InvestorProfile createDefault(String userId) {
        LocalDateTime now = MarketTime.now();
        return new InvestorProfile(
            userId,
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE,
            BigDecimal.valueOf(100),  // 100万
            BigDecimal.valueOf(20),   // 单笔20万（20%）
            now,
            now
        );
    }

    /**
     * 验证画像有效性
     */
    /**
     * 校验 —— **允许部分画像**，只校验"给了的字段"。
     *
     * <p>原来的实现要求风险/期限/风格/资金/单笔**全部非空**。
     * 那是 5 步问卷时代的产物：走完流程必然字段齐全，所以"不全 = 坏数据"。
     *
     * <p>现在画像是**部分更新**语义（用户常常只想改一项，例如"风险调高一点"），
     * 全字段必填会让这类更新被 {@link UserProfileCodec} **静默丢弃**
     * （它校验不过就 warn 后返回）—— 表现为"我说了改了，但没生效"。
     *
     * <p>所以规则改成：userId 必须有效；其余字段**存在才校验**，
     * 且"单笔上限 ≤ 总资金"只在两者都有时才检查。
     */
    public boolean isValid() {
        if (userId == null || userId.isBlank()) return false;
        if (totalCapital != null && totalCapital.compareTo(BigDecimal.ZERO) <= 0) return false;
        if (maxSinglePosition != null
            && maxSinglePosition.compareTo(BigDecimal.ZERO) <= 0) return false;
        if (totalCapital != null && maxSinglePosition != null
            && maxSinglePosition.compareTo(totalCapital) > 0) return false;
        return true;
    }

    /** 画像是否"完整"（五类字段齐全）—— 个性化建议需要完整画像，部分画像只能给通用口径。 */
    public boolean isComplete() {
        return riskTolerance != null && horizon != null && style != null
            && totalCapital != null && maxSinglePosition != null;
    }

    /**
     * 计算风险预算（80%仓位）
     */
    public BigDecimal riskBudget() {
        return totalCapital.multiply(BigDecimal.valueOf(0.8));
    }
}
