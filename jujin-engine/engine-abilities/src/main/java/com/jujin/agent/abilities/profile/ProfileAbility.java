package com.jujin.agent.abilities.profile;

import com.jujin.agent.account.profile.ProfileFacts;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/**
 * 画像能力 —— 用户是谁，决定了"该给什么样的建议"。
 *
 * <p><b>这个能力补的是一处真实的退步</b>：旧路 `ChatAgent` 有画像引导
 * （`ProfileGuidanceAgent` 的多轮问答状态机），而 agent 模式下没有对应工具 ——
 * 也就是说切到 agent 后，用户无法再设置画像，而画像又被诊断/推荐使用。
 *
 * <p><b>两个工具的分工</b>：
 * <table>
 *   <tr><th>工具</th><th>作用</th><th>副作用</th></tr>
 *   <tr><td>{@code get_profile}</td><td>读当前画像（风险/期限/风格/资金）</td><td>READ</td></tr>
 *   <tr><td>{@code setup_profile}</td><td>引导式设置：开始 / 回答某一步</td><td><b>WRITE</b>（会落盘）</td></tr>
 * </table>
 *
 * <p><b>为什么引导是一个工具而不是每步一个</b>：`ProfileGuidanceAgent` 是**按 userId 保存进度的状态机**
 * （`ConversationSession`）。分成"问风险/问期限/问资金"多个工具，就得让模型自己记"问到第几步了" ——
 * 而进度已经存在服务端。所以这里只暴露"开始/作答"两个动作，步进由状态机管。
 */
public final class ProfileAbility implements Ability {

    private final ProfileFacts facts;

    @Inject
    public ProfileAbility(ProfileFacts facts) {
        this.facts = facts;
    }

    @Override public String id() { return "profile"; }
    @Override public String name() { return "投资画像"; }
    @Override public String description() {
        return "了解并设置用户是谁：风险承受、投资期限、风格偏好、资金规模。画像会影响诊断风格与推荐结果。";
    }
    @Override public String whenToUse() {
        return "用户问「适合买什么/怎么配」而画像未知时；或用户主动说「设置画像/更新我的偏好」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(getProfile(ctx), setupProfile(ctx));
    }

    // ── get_profile ─────────────────────────────────────────

    Tool getProfile(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "get_profile"; }
            @Override public String description() {
                return "读当前账户的投资画像。没有画像时明确返回「未设置」，而不是空对象。";
            }
            @Override public String whenToUse() {
                return "要给出个性化建议（诊断档位、推荐、仓位）之前 —— 先确认用户是谁";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                var p = facts.load(ctx.accountId());
                if (p == null) {
                    // 未设置要明说 —— 空对象会让模型以为"有画像但字段都空"
                    return "未设置投资画像（账户：" + ctx.accountName() + "）。\n"
                        + "可以从用户原话里提取后一次写入（setup_profile 支持部分更新）："
                        + "风险承受 / 投资期限 / 风格 / 总资金 / 单笔上限。\n"
                        + "在画像补齐之前，个性化建议只能按通用口径给。\n\n"
                        + decisionPolicy();
                }
                return facts.describe(p) + "\n\n" + decisionPolicy();
            }
        };
    }

    /**
     * 通用决策阈值：是**策略默认值**，不是行情/财报事实。
     *
     * <p>放在工具输出里有两个原因：模型不需要自行发明阈值；这些数字
     * 有明确出处（策略口径），不会在 grounding 里被误判成“无源推算”。
     * 用户画像可以覆盖单票上限等字段，覆盖时应明确说明。
     */
    private static String decisionPolicy() {
        return "通用决策阈值（默认策略，不是行情/财报数据；用户画像可覆盖）：\n"
            + "- 单票上限：10%\n"
            + "- 首笔仓位：计划仓位的 1/3\n"
            + "- 首笔占总资产上限：3.3%（单票上限 10% × 首笔 1/3）\n"
            + "- 逆向安全边际下限：30%\n"
            + "- 单季毛利率失效线：19%\n"
            + "- 单季毛利率修复关注线：20%\n"
            + "- 税负转嫁验证线：50%（达到或超过 50% 视为转嫁成功）\n"
            + "- 止损价/前低：必须调用 get_price_history 的区间最低价/当前回撤，不得引用历史上下文\n"
            + "- 政策口径（截至 2026-12-10）：电池消费税 2027-09-01 起 4%；电池出口退税 2027-01-01 起取消，以最新公告为准";
    }

    // ── setup_profile ───────────────────────────────────────

    /**
     * 写画像 —— **一次调用写字段，不再有多轮状态机**。
     *
     * <p>原来这里是 `action=start|answer` 的步进接口，服务端存"问到第几步"。
     * 那套东西（{@code ProfileGuidanceAgent} 390 行 + {@code ConversationSession}）
     * 本质是**固定问卷脚本**，模型只负责把用户原话转发进去 —— 反而比模型直接聊更差：
     * 用户说"我比较保守，打算放三年，二十万"这种一句话答完三项，
     * 固定脚本接不住，得让人家重新按 1/2/3 答。
     *
     * <p>改为：模型从对话里提取，**部分更新**（没给的字段不动）。
     */
    Tool setupProfile(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "setup_profile"; }
            @Override public String description() {
                return "设置/更新投资画像（**部分更新**，只改给出的字段）。**会写入本地画像文件**。\n"
                    + "\n五类字段都可选，但至少给一个：\n"
                    + "- riskTolerance：" + com.jujin.agent.account.profile.ProfileFacts.riskOptions()
                    + "\n- horizon：" + com.jujin.agent.account.profile.ProfileFacts.horizonOptions()
                    + "\n- style：" + com.jujin.agent.account.profile.ProfileFacts.styleOptions()
                    + "\n- totalCapital / maxSinglePosition：单位为**万元**\n"
                    + "\n从用户原话里提取即可（例如「比较保守、投三年、二十万」→ 三个字段一次写完），"
                    + "不要逐项追问成问卷。"
                    + "\n\n**先用 get_profile 看已有值**：部分更新只覆盖你给出的字段。";
            }
            @Override public String whenToUse() {
                return "用户提到自己的风险偏好/投资期限/风格/资金规模时；或明确说「设置画像/更新偏好」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "riskTolerance", Map.of("type", "string",
                        "description", "CONSERVATIVE(保守型) / BALANCED(稳健型) / AGGRESSIVE(进取型)"),
                    "horizon", Map.of("type", "string",
                        "description", "SHORT_TERM(短期 <1年) / MEDIUM_TERM(中期 1-3年) / LONG_TERM(长期 >3年)"),
                    "style", Map.of("type", "string",
                        "description", "VALUE(价值) / GROWTH(成长) / TREND(趋势)"),
                    "totalCapital", Map.of("type", "number", "description", "总资金（万元）"),
                    "maxSinglePosition", Map.of("type", "number", "description", "单笔上限（万元）")));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                var risk = com.jujin.agent.account.profile.ProfileFacts
                    .parseRisk(str(args.get("riskTolerance")));
                var horizon = com.jujin.agent.account.profile.ProfileFacts
                    .parseHorizon(str(args.get("horizon")));
                var style = com.jujin.agent.account.profile.ProfileFacts
                    .parseStyle(str(args.get("style")));
                var total = money(args.get("totalCapital"));
                var single = money(args.get("maxSinglePosition"));

                // 给了值却解析不出来 → 明确报错并给可选清单，**不静默丢弃**
                if (str(args.get("riskTolerance")) != null && risk == null) {
                    return ToolResult.failed("风险承受无法识别：" + args.get("riskTolerance")
                        + "。可选：" + com.jujin.agent.account.profile.ProfileFacts.riskOptions());
                }
                if (str(args.get("horizon")) != null && horizon == null) {
                    return ToolResult.failed("投资期限无法识别：" + args.get("horizon")
                        + "。可选：" + com.jujin.agent.account.profile.ProfileFacts.horizonOptions());
                }
                if (str(args.get("style")) != null && style == null) {
                    return ToolResult.failed("风格无法识别：" + args.get("style")
                        + "。可选：" + com.jujin.agent.account.profile.ProfileFacts.styleOptions());
                }
                if (moneyInvalid(args.get("totalCapital")) || moneyInvalid(args.get("maxSinglePosition"))) {
                    return ToolResult.failed("资金必须为正数（单位：万元）。");
                }
                if (risk == null && horizon == null && style == null && total == null && single == null) {
                    return ToolResult.failed("没有可写入的字段 —— 至少给一个（riskTolerance / horizon / style / "
                        + "totalCapital / maxSinglePosition）。");
                }

                var merged = facts.apply(ctx.accountId(), new com.jujin.agent.account.profile.InvestorProfile(
                    ctx.accountId(), risk, horizon, style, total, single, null, null));
                return ToolResult.ok("画像已更新：\n" + facts.describe(merged));
            }
        };
    }

    private static String str(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    private static java.math.BigDecimal money(Object v) {
        if (v instanceof Number n) return java.math.BigDecimal.valueOf(n.doubleValue());
        if (v instanceof String s && !s.isBlank()) {
            try {
                return new java.math.BigDecimal(s.strip());
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean moneyInvalid(Object v) {
        if (v == null) return false;
        if (v instanceof String s && s.isBlank()) return false;
        var b = money(v);
        return b == null || b.signum() <= 0;
    }
}
