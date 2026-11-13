package com.jujin.agent.command;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.AbilityContext;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * “导出准确率报告”命令 —— 生成 Markdown 正文，不落盘。
 *
 * <p>Web 把它下载成文件，TUI 写到当前目录，Agent 直接读取 toolText；
 * 三端拿到的是同一份内容，避免各自拼接报告。
 */
public final class ExportAccuracyReportCommand implements CommandHandler {

    public static final String ID = "export_accuracy_report";

    public static final CommandDescriptor DESCRIPTOR = new CommandDescriptor(
        ID,
        "导出准确率报告",
        "生成当前账户的准确率报告（Markdown），包含样本、质量、命中率、校准和待回填摘要。",
        "用户要求导出准确率报告、发给自己、或让 agent 读完整报告时",
        Map.of("type", "object", "properties", Map.of(
            "source", Map.of("type", "string", "enum", java.util.List.of("diagnosis", "backtest"),
                "description", "样本来源；默认 diagnosis")
        )),
        Sensitivity.READ,
        CostTier.FREE,
        true
    );

    private final LedgerStats stats;
    private final LedgerBackfill backfill;

    public ExportAccuracyReportCommand(LedgerStats stats, LedgerBackfill backfill) {
        this.stats = stats;
        this.backfill = backfill;
    }

    @Override
    public CommandResult execute(AbilityContext context, Map<String, Object> args) {
        String source = source(args);
        if (source == null) return CommandResult.failed("source 只能是 diagnosis / backtest");
        LocalDate today = LocalDate.now();
        var s = stats.compute(context.accountId(), source);
        var pending = LedgerStats.SOURCE_DIAGNOSIS.equals(source)
            ? backfill.pendingView(context.accountId(), today, 500)
            : java.util.List.<LedgerBackfill.PendingView>of();
        String filename = "accuracy-report-" + source + "-" + today + ".md";
        String content = render(context.accountId(), today, source, s, pending);
        var data = new LinkedHashMap<String, Object>();
        data.put("account", context.accountId());
        data.put("source", source);
        data.put("filename", filename);
        data.put("contentType", "text/markdown; charset=utf-8");
        data.put("content", content);
        data.put("generatedAt", today.toString());
        data.put("pendingCount", pending.size());
        String message = "报告已生成：" + filename + "（" + content.length() + " 字符）。";
        return CommandResult.ok(data, message, content);
    }

    private static String render(String account, LocalDate today, String source,
                                 LedgerStats.Summary s,
                                 java.util.List<LedgerBackfill.PendingView> pending) {
        var out = new StringBuilder();
        out.append("# 准确率报告（").append(sourceLabel(source)).append("）\n\n");
        out.append("- 账户：").append(account).append('\n');
        out.append("- 来源：").append(sourceLabel(source)).append('\n');
        out.append("- 生成日期：").append(today).append('\n');
        out.append("- 可用已回填：").append(s.totalRows())
            .append(" 条｜质量不可用/未知：").append(s.excludedRows())
            .append(" 条｜方向样本：").append(s.directionalTotal())
            .append(" 条｜未知置信度：").append(s.unknownConfidenceRows()).append(" 条\n\n");

        out.append("## 质量分布\n\n");
        if (s.qualityCounts().isEmpty()) {
            out.append("（无已回填样本）\n");
        } else {
            out.append("| 质量 | 条数 |\n|---|---:|\n");
            var sorted = new TreeMap<>(s.qualityCounts());
            sorted.forEach((k, v) -> out.append("| ").append(k).append(" | ")
                .append(v).append(" |\n"));
        }

        out.append("\n## 策略统计\n\n");
        appendBuckets(out, s.byStrategy());
        out.append("\n## 持有期统计\n\n");
        appendBuckets(out, s.byHorizon());
        out.append("\n## 置信度校准\n\n");
        appendCalibration(out, s);

        out.append("\n## 待回填\n\n");
        if (LedgerStats.SOURCE_BACKTEST.equals(source)) {
            out.append("回测样本不产生真实诊断的待回填视图。\n");
        } else if (pending.isEmpty()) {
            out.append("暂无待回填决策。\n");
        } else {
            var earliest = pending.stream().map(LedgerBackfill.PendingView::dueDate)
                .min(Comparator.naturalOrder()).orElse(null);
            long due = pending.stream().filter(p -> p.daysUntilDue() <= 0).count();
            out.append("共 ").append(pending.size()).append(" 条");
            if (earliest != null) out.append("，最早到期 ").append(earliest);
            if (due > 0) out.append("，已到期 ").append(due).append(" 条");
            out.append("。\n\n");
            out.append("| 到期日 | 标的 | 策略 | 决策 | 质量 |\n|---|---|---|---|---|\n");
            pending.stream().sorted(Comparator.comparing(LedgerBackfill.PendingView::dueDate))
                .limit(10).forEach(p -> out.append("| ").append(p.dueDate())
                    .append(" | ").append(p.ticker())
                    .append(" | ").append(p.strategy())
                    .append(" | ").append(p.decision())
                    .append(" | ").append(p.quality()).append(" |\n"));
            if (pending.size() > 10) out.append("\n（仅列出最近 10 条，共 ")
                .append(pending.size()).append(" 条）\n");
        }

        out.append("\n## 口径说明\n\n");
        for (String note : s.notes()) out.append("- ").append(note).append('\n');
        out.append("\n> 本报告只统计已回填且质量可用的样本；未回填不是 0% 胜率。\n");
        return out.toString();
    }

    private static void appendBuckets(StringBuilder out, java.util.List<LedgerStats.Bucket> buckets) {
        if (buckets.isEmpty()) {
            out.append("暂无可统计样本（不是 0% 胜率）。\n");
            return;
        }
        out.append("| 分组 | 样本 | 方向命中 | 超额命中 | 平均置信度 | 结论 |\n")
            .append("|---|---:|---:|---:|---:|---|\n");
        for (var b : buckets) {
            out.append("| ").append(b.key())
                .append(" | ").append(b.samples())
                .append(" | ").append(rate(b.directionHitRate()))
                .append(" | ").append(rate(b.excessHitRate()))
                .append(" | ").append(rate(b.avgConfidence()))
                .append(" | ").append(b.sufficient() ? "样本足够" : "样本不足")
                .append(" |\n");
        }
    }

    private static void appendCalibration(StringBuilder out, LedgerStats.Summary s) {
        if (s.calibration().isEmpty()) {
            out.append("暂无可校准样本");
            if (s.unknownConfidenceRows() > 0) {
                out.append("（").append(s.unknownConfidenceRows())
                    .append(" 条 confidence=0 已归为未知）");
            }
            out.append("。\n");
            return;
        }
        out.append("| 区间 | 样本 | 宣称置信度 | 实际方向命中 | 结论 |\n")
            .append("|---|---:|---:|---:|---|\n");
        for (var c : s.calibration()) {
            out.append("| ").append(c.band())
                .append(" | ").append(c.samples())
                .append(" | ").append(String.format(java.util.Locale.ROOT, "%.1f%%", c.claimedAvg()))
                .append(" | ").append(rate(c.actualHitRate()))
                .append(" | ").append(c.sufficient() ? "样本足够" : "样本不足")
                .append(" |\n");
        }
    }

    /** `-1/null` = 没有可计算样本；不能打印成 0%。 */
    private static String rate(Double v) {
        return v == null || v < 0 ? "—"
            : String.format(java.util.Locale.ROOT, "%.1f%%", v * 100);
    }

    private static String sourceLabel(String source) {
        return LedgerStats.SOURCE_BACKTEST.equals(source) ? "回测样本" : "真实诊断";
    }

    private static String source(Map<String, Object> args) {
        String raw = args.get("source") == null ? LedgerStats.SOURCE_DIAGNOSIS
            : String.valueOf(args.get("source"));
        try {
            String normalized = LedgerStats.normalizeSource(raw);
            return normalized == null ? LedgerStats.SOURCE_DIAGNOSIS : normalized;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
