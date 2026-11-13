package com.jujin.agent.command;

import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.AbilityContext;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * “刷新校准”命令 —— 只读地重新计算当前账本的校准快照。
 *
 * <p>校准是读取视图（{@code ConfidenceCalibrator} 不落盘）；这里不假装“写入了新校准”，
 * 只把同一份全量口径重新算一遍，供 Web/TUI/Agent 三端展示。
 */
public final class RefreshCalibrationCommand implements CommandHandler {

    public static final String ID = "refresh_calibration";

    public static final CommandDescriptor DESCRIPTOR = new CommandDescriptor(
        ID,
        "刷新校准",
        "按当前账本重新计算置信度校准快照（只读；不会修改账本或校准记录）。",
        "用户要求刷新报告里的校准数据、或想确认当前校准样本是否变化时",
        Map.of("type", "object", "properties", Map.of(
            "source", Map.of("type", "string", "enum", java.util.List.of("diagnosis", "backtest"),
                "description", "样本来源；默认 diagnosis")
        )),
        Sensitivity.READ,
        CostTier.FREE,
        true
    );

    private final LedgerStats stats;

    public RefreshCalibrationCommand(LedgerStats stats) {
        this.stats = stats;
    }

    @Override
    public CommandResult execute(AbilityContext context, Map<String, Object> args) {
        String source = source(args);
        if (source == null) return CommandResult.failed("source 只能是 diagnosis / backtest");
        var s = stats.compute(context.accountId(), source);
        var calibration = new ArrayList<Map<String, Object>>();
        int samples = 0;
        for (var c : s.calibration()) {
            samples += c.samples();
            var m = new LinkedHashMap<String, Object>();
            m.put("band", c.band());
            m.put("samples", c.samples());
            m.put("claimedAvgPercent", c.claimedAvg());
            m.put("actualHitRate", c.actualHitRate());
            m.put("sufficient", c.sufficient());
            calibration.add(m);
        }
        var data = new LinkedHashMap<String, Object>();
        data.put("account", context.accountId());
        data.put("source", source);
        data.put("asOf", LocalDate.now().toString());
        data.put("usableRows", s.totalRows());
        data.put("samples", samples);
        data.put("unknownConfidenceRows", s.unknownConfidenceRows());
        data.put("qualityCounts", s.qualityCounts());
        data.put("calibration", calibration);
        data.put("notes", s.notes());

        String message = calibration.isEmpty()
            ? "暂无可校准样本：当前没有质量可用且 confidence>0 的回填决策。"
            : "校准已刷新：" + calibration.size() + " 个区间，样本 " + samples + " 条。";
        var tool = new StringBuilder(message);
        for (var c : s.calibration()) {
            tool.append("\n  ").append(c.band()).append("：宣称 ")
                .append(Math.round(c.claimedAvg())).append("% → 实际 ")
                .append(pct(c.actualHitRate())).append("（").append(c.samples()).append(" 条")
                .append(c.sufficient() ? "" : "，样本不足").append("）");
        }
        return CommandResult.ok(data, message, tool.toString());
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

    private static String pct(double v) {
        return v < 0 ? "—" : String.format(java.util.Locale.ROOT, "%.1f%%", v * 100);
    }
}
