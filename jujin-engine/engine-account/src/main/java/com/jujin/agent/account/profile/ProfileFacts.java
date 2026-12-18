package com.jujin.agent.account.profile;

import com.jujin.agent.storage.MarketTime;

import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * 画像读写的事实层。
 *
 * <p><b>2026-11-05 重构：多轮问答状态机已退场</b>。
 * 原来的 {@code ProfileGuidanceAgent}（390 行）是一套**固定问卷脚本**：
 * 问风险 → 问期限 → 问资金 → 5 步走完。它把"模型该干的事"写成了 if-else，
 * 而进度还存在服务端（`ConversationSession`），模型只在用户回答后把原话递进去 ——
 * **模型退化成了一次转发器**。
 *
 * <p>agent 化之后应该反过来：**用户怎么聊都行，模型从对话里提取出字段，
 * 一次性写入**。所以本类现在只做三件不需要"对话状态"的事：
 * <ol>
 *   <li>{@link #load} —— 读</li>
 *   <li>{@link #describe} —— 说人话</li>
 *   <li>{@link #apply} —— **部分更新**（没给的字段不动）</li>
 * </ol>
 *
 * <p>步进、追问、澄清全部交给模型 —— 它本来就更擅长这个，
 * 而固定脚本只会把"用户说不出『1/2/3』"变成一次失败。
 */
public final class ProfileFacts {

    private final UserProfilePort store;

    @Inject
    public ProfileFacts(UserProfilePort store) {
        this.store = store;
    }

    /** 读画像（无则 null）。 */
    public InvestorProfile load(String accountId) {
        return store.load(accountId).orElse(null);
    }

    /**
     * 部分更新并落盘 —— **只改给出的字段**。
     *
     * <p>为什么是"部分更新"而不是整条替换：用户常常只想改一项（"我风险调高一点"）。
     * 整条替换会要求模型先读出全部字段再原样写回，多一次调用，也多一次写错的机会。
     */
    public InvestorProfile apply(String accountId, InvestorProfile patch) {
        var existing = store.load(accountId).orElse(null);
        var now = MarketTime.now();
        var merged = new InvestorProfile(
            accountId,
            patch.riskTolerance() != null ? patch.riskTolerance()
                : existing == null ? null : existing.riskTolerance(),
            patch.horizon() != null ? patch.horizon()
                : existing == null ? null : existing.horizon(),
            patch.style() != null ? patch.style()
                : existing == null ? null : existing.style(),
            patch.totalCapital() != null ? patch.totalCapital()
                : existing == null ? null : existing.totalCapital(),
            patch.maxSinglePosition() != null ? patch.maxSinglePosition()
                : existing == null ? null : existing.maxSinglePosition(),
            existing == null || existing.createdAt() == null ? now : existing.createdAt(),
            now);
        store.save(merged);
        return merged;
    }

    /** 人读描述（含资金与单笔上限；未设置的字段不伪造）。 */
    public String describe(InvestorProfile p) {
        if (p == null) return "（无画像）";
        var sb = new StringBuilder();
        sb.append("投资画像（账户：").append(p.userId()).append("）\n");
        sb.append("- 风险承受：").append(p.riskTolerance() == null ? "未填" : p.riskTolerance().label())
            .append('\n');
        sb.append("- 投资期限：").append(p.horizon() == null ? "未填" : p.horizon().label()).append('\n');
        sb.append("- 风格偏好：").append(p.style() == null ? "未填" : p.style().label()).append('\n');
        sb.append("- 总资金：").append(money(p.totalCapital(), "万元")).append('\n');
        sb.append("- 单笔上限：").append(money(p.maxSinglePosition(), "万元")).append('\n');
        if (p.updatedAt() != null) sb.append("- 更新于：").append(p.updatedAt()).append('\n');
        return sb.toString().trim();
    }

    // ── 枚举解析（模型可能给英文常量，也可能给中文标签）──────

    /** @return 解析失败返回 null，由调用方明确报错，不静默回落默认值 */
    public static InvestorProfile.RiskTolerance parseRisk(String raw) {
        return parse(raw, InvestorProfile.RiskTolerance.values(),
            InvestorProfile.RiskTolerance::label);
    }

    public static InvestorProfile.InvestmentHorizon parseHorizon(String raw) {
        return parse(raw, InvestorProfile.InvestmentHorizon.values(),
            InvestorProfile.InvestmentHorizon::label);
    }

    public static InvestorProfile.InvestmentStyle parseStyle(String raw) {
        return parse(raw, InvestorProfile.InvestmentStyle.values(),
            InvestorProfile.InvestmentStyle::label);
    }

    /**
     * 名称或标签匹配（大小写/空格宽松）。
     *
     * <p>接受中文标签是必需的：用户和模型都会说"稳健型"而不是 `BALANCED`。
     * 但**解析不出来就返回 null** —— 静默回落到默认值会让"我说了进取型却被存成稳健"
     * 这种错误悄无声息。
     */
    private static <E> E parse(String raw, E[] values, java.util.function.Function<E, String> label) {
        if (raw == null || raw.isBlank()) return null;
        String norm = norm(raw);
        for (E v : values) {
            // 两侧用**同一套归一**：常量名与中文标签都要能对上
            // （"稳健型" vs label "稳健型" vs name "BALANCED"）
            if (norm(v.toString()).equals(norm)) return v;
            if (norm(label.apply(v)).equals(norm)) return v;
            // 口语前缀：短期/长期、价值/成长/趋势
            if (norm(v.toString()).startsWith(norm) && norm.length() >= 2) return v;
        }
        return null;
    }

    /** 归一：去空白、"型"、"投资"，小写。两侧必须用同一套，否则"稳健型"认不出来。 */
    private static String norm(String s) {
        return s.strip().replace("型", "").replace("投资", "").toLowerCase(Locale.ROOT);
    }

    /** 可选标签清单（报错时给模型看）。 */
    public static String riskOptions() {
        var sb = new StringBuilder();
        for (var v : InvestorProfile.RiskTolerance.values()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(v.name()).append('（').append(v.label()).append('）');
        }
        return sb.toString();
    }

    public static String horizonOptions() {
        var sb = new StringBuilder();
        for (var v : InvestorProfile.InvestmentHorizon.values()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(v.name()).append('（').append(v.label()).append('）');
        }
        return sb.toString();
    }

    public static String styleOptions() {
        var sb = new StringBuilder();
        for (var v : InvestorProfile.InvestmentStyle.values()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(v.name()).append('（').append(v.label()).append('）');
        }
        return sb.toString();
    }

    private static String money(BigDecimal v, String unit) {
        return v == null ? "未填" : v.stripTrailingZeros().toPlainString() + " " + unit;
    }
}
