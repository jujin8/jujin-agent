package com.jujin.agent.abilities.trackrecord;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 决策复盘 —— **"我准不准"**。
 *
 * <p><b>为什么它必须是一个独立能力</b>：投资画像回答"你是谁"（用户的事实），
 * 复盘回答"我判断得准不准"（agent 自己的事实）。主体不同，混在一起概念就糊了。
 *
 * <p><b>它存在的意义</b>：没有它，agent 被问"你的建议靠谱吗"只能回答
 * "我用了 7 位分析师 + 辩论" —— 那是**论证过程**，不是**历史表现**。
 * 有了它才能拿出"过去 N 次 BUY 的方向命中率 X%、超额命中率 Y%"。
 *
 * <p><b>输出纪律（比数字更重要）</b>：
 * <ul>
 *   <li>样本不足时**必须**把"不足以当结论"顶在结论前面 —— 1 条样本也能算 100% 胜率</li>
 *   <li>方向命中与超额命中**分开报** —— 牛市里看多几乎必对，那不是能力</li>
 *   <li>没有数据就说"还没有数据"，**不给 0%**</li>
 * </ul>
 */
public final class TrackRecordAbility implements Ability {

    private final LedgerStats stats;
    /** 产品命令适配器；测试/裁剪场景可为 null。 */
    private final CommandBus commands;
    /** 待回填视图；测试/裁剪场景可为 null（工具会明确说明不可用）。 */
    private final com.jujin.agent.judgment.LedgerBackfill backfill;

    @Inject
    public TrackRecordAbility(LedgerStats stats, CommandBus commands,
                              com.jujin.agent.judgment.LedgerBackfill backfill) {
        this.stats = stats;
        this.commands = commands;
        this.backfill = backfill;
    }

    public TrackRecordAbility(LedgerStats stats, CommandBus commands) {
        this(stats, commands, null);
    }

    /** 兼容旧测试：只暴露复盘工具。 */
    public TrackRecordAbility(LedgerStats stats) {
        this(stats, null, null);
    }

    @Override public String id() { return "trackrecord"; }
    @Override public String name() { return "决策复盘"; }
    @Override public String description() {
        return "回顾历史判断的准确性（方向命中率、超额命中率、置信度校准），"
            + "并提供账本回填/校准刷新/准确率导出等产品命令。";
    }
    @Override public String whenToUse() {
        return "用户问「你准不准 / 你的建议靠谱吗 / 之前那些判断后来怎么样 / 命中率多少」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        var tools = new ArrayList<Tool>();
        tools.add(trackRecord(ctx));
        if (commands != null) {
            for (var d : commands.descriptors()) tools.add(commandTool(d, ctx));
        }
        return List.copyOf(tools);
    }

    /** 产品命令与 Web/TUI 共用同一执行入口；审批仍走 Tool 的 Sensitivity。 */
    private Tool commandTool(CommandDescriptor d, AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return d.id(); }
            @Override public String description() { return d.description(); }
            @Override public String whenToUse() { return d.whenToUse(); }
            @Override public Map<String, Object> parametersSchema() { return d.parametersSchema(); }
            @Override public Sensitivity sensitivity() { return d.sensitivity(); }
            @Override public CostTier costTier() { return d.costTier(); }

            @Override public ToolResult invoke(Map<String, Object> args) {
                return commands.execute(new CommandInvocation(ctx, d.id(), args,
                    CommandOrigin.AGENT, null)).toToolResult();
            }
        };
    }

    private Tool trackRecord(AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "get_track_record"; }
            @Override public String description() {
                return "回顾历史决策的实际结果：方向命中率、超额命中率、平均回撤、置信度校准。"
                    + "\n\n**口径**：方向命中 = BUY 后涨 / SELL 后跌（HOLD 不计入）；"
                    + "超额命中 = 跑赢策略基准。两者分开看。"
                    + "\n\n**样本不足时会明说**，不要把小数当结论。";
            }
            @Override public String whenToUse() {
                return "用户问「你准不准」「命中率多少」「之前判断后来对不对」时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "strategy", Map.of("type", "string",
                        "description", "只看某个策略（可选，如 momentum / value）"),
                    "includePending", Map.of("type", "boolean",
                        "description", "是否附上待回填决策清单（默认 false；只读，不触发回填）"),
                    "pendingLimit", Map.of("type", "integer",
                        "description", "待回填清单最多几条（默认 20，上限 100）")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                var summary = stats.compute(actx.accountId());
                if (summary.totalRows() == 0) {
                    return "还没有可复盘的数据。\n"
                        + "回填要等决策**到期**（按策略持仓周期：value 120 天 / garp 80 / "
                        + "aigu·pullback 60 / momentum 40 个交易日），所以新装的系统一开始一定是空的。\n"
                        + "这不是「一条都没对」，是「还没有结算」。"
                        + pendingSection(actx, args);
                }

                String only = args.get("strategy") == null ? null
                    : String.valueOf(args.get("strategy")).strip().toLowerCase(Locale.ROOT);
                var sb = new StringBuilder();

                // 样本不足 → 先泼冷水，再给数（顺序很重要：先给数会被当结论）
                boolean anySufficient = summary.byStrategy().stream()
                    .filter(b -> only == null || b.key().equalsIgnoreCase(only))
                    .anyMatch(LedgerStats.Bucket::sufficient);
                if (!anySufficient) {
                    sb.append("⚠️ 样本量不足（每组 < ").append(LedgerStats.MIN_SAMPLES)
                        .append(" 条），下面的比例**只能当参考，不能当结论**。\n\n");
                }

                sb.append("已结算决策：").append(summary.totalRows())
                    .append(" 条；其中有方向预期（非 HOLD）").append(summary.directionalTotal())
                    .append(" 条。\n");
                if (summary.excludedRows() > 0) {
                    sb.append("另有 ").append(summary.excludedRows())
                        .append(" 条质量不可用/未知的已回填决策已排除。\n");
                }
                if (summary.unknownConfidenceRows() > 0) {
                    sb.append("另有 ").append(summary.unknownConfidenceRows())
                        .append(" 条 confidence=0（未知）：参与方向/收益，不参与校准。\n");
                }
                if (!summary.qualityCounts().isEmpty()) {
                    sb.append("质量分布：").append(summary.qualityCounts()).append("\n");
                }
                sb.append("\n");

                boolean printed = false;
                for (var b : summary.byStrategy()) {
                    if (only != null && !b.key().equalsIgnoreCase(only)) continue;
                    printed = true;
                    sb.append("【").append(b.key()).append("】样本 ").append(b.samples());
                    if (b.directional() > 0) {
                        sb.append("｜方向命中 ").append(pct(b.directionHitRate()))
                            .append("（").append(b.directional()).append(" 条）");
                    }
                    if (b.excessHitRate() >= 0) {
                        sb.append("｜超额命中 ").append(pct(b.excessHitRate()));
                    }
                    sb.append('\n');
                    sb.append("  平均收益 ").append(pct(b.avgRet()))
                        .append("｜平均超额 ").append(pct(b.avgExcess()))
                        .append("｜平均最大不利偏移 ").append(pct(b.avgMae()))
                        .append("｜最差 ").append(pct(b.worstMae())).append('\n');
                    if (!b.sufficient()) {
                        sb.append("  （样本不足，以上仅供参考）\n");
                    }
                }
                if (!printed) {
                    sb.append("没有策略 ").append(only).append(" 的已结算记录。\n");
                }

                if (!summary.calibration().isEmpty()) {
                    sb.append("\n置信度校准（宣称 vs 实际方向命中）：\n");
                    for (var c : summary.calibration()) {
                        sb.append("  ").append(c.band()).append("：宣称 ")
                            .append(Math.round(c.claimedAvg())).append("% → 实际 ")
                            .append(pct(c.actualHitRate())).append("（")
                            .append(c.samples()).append(" 条")
                            .append(c.sufficient() ? "" : "，样本不足").append("）\n");
                    }
                    sb.append("  差距大说明置信度这个数不可信，应下调它的权重。\n");
                }

                sb.append(pendingSection(actx, args));
                sb.append("\n口径：方向命中 = BUY 后涨 / SELL 后跌（HOLD 不计入）；"
                    + "超额命中 = 跑赢策略基准。**两者分开看** —— 牛市里看多几乎必对，那不是能力。");
                return sb.toString();
            }

            /** 只读待回填清单；不触发回填，也不把未到期决策说成已结算。 */
            private String pendingSection(AbilityContext actx, Map<String, Object> args) {
                if (!truthy(args.get("includePending"))) return "";
                if (backfill == null) {
                    return "\n\n待回填视图不可用（回填服务未装配）。";
                }
                int limit = intArg(args.get("pendingLimit"), 20, 1, 100);
                List<com.jujin.agent.judgment.LedgerBackfill.PendingView> pending;
                try {
                    pending = backfill.pendingView(actx.accountId(), MarketTime.today(), limit);
                } catch (RuntimeException e) {
                    return "\n\n待回填视图读取失败："
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
                if (pending.isEmpty()) {
                    return "\n\n待回填：暂无待回填决策（可能还没有诊断，或都还没到期）。";
                }
                var out = new StringBuilder("\n\n待回填（最多 ").append(limit).append(" 条）：\n");
                int due = 0;
                for (var p : pending) {
                    if ("DUE".equals(p.maturity())) due++;
                    out.append("  - ").append(p.asOf()).append(' ').append(p.ticker())
                        .append(' ').append(p.strategy()).append(' ').append(p.decision())
                        .append(" · 到期 ").append(p.dueDate());
                    if (p.daysUntilDue() > 0) {
                        out.append("（还有 ").append(p.daysUntilDue()).append(" 天）");
                    } else if (p.daysUntilDue() < 0) {
                        out.append("（已过 ").append(-p.daysUntilDue()).append(" 天）");
                    } else {
                        out.append("（今天）");
                    }
                    out.append(" · ").append(p.maturity());
                    if (p.quality() != null && !p.quality().isBlank()) {
                        out.append(" · 质量 ").append(p.quality());
                    }
                    out.append('\n');
                }
                out.append("共 ").append(pending.size()).append(" 条，其中到期 ").append(due)
                    .append(" 条；到期后用 ledger_backfill 回填，未到期不能当作已结算。");
                return out.toString();
            }
        };
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean b) return b;
        return value != null && "true".equalsIgnoreCase(String.valueOf(value).strip());
    }

    private static int intArg(Object value, int fallback, int min, int max) {
        int v = fallback;
        if (value instanceof Number n) v = n.intValue();
        else if (value != null) {
            try { v = Integer.parseInt(String.valueOf(value).strip()); }
            catch (NumberFormatException ignored) { }
        }
        return Math.max(min, Math.min(max, v));
    }

    private static String pct(double v) {
        if (!Double.isFinite(v) || v < 0 && v == -1) return "无数据";
        return String.format(Locale.ROOT, "%.1f%%", v * 100);
    }
}
