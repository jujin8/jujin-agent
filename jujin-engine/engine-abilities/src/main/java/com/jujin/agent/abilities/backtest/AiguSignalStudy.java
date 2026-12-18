package com.jujin.agent.abilities.backtest;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.quant.factor.SingleStockEventStudy;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.TradingCalendar;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** aigu_signal_study：单票艾古技术信号的前向表现。 */
final class AiguSignalStudy {

    private static final int MAX_YEARS = 10;

    private final KlineReadPort klines;
    private final StockCatalogPort stockIndex;

    AiguSignalStudy(KlineReadPort klines, StockCatalogPort stockIndex) {
        this.klines = klines;
        this.stockIndex = stockIndex;
    }

    ToolResult run(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("aigu_signal_study 只支持 CN 市场（艾古规则与 000905 基准都是 A 股口径）；"
                + "当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（部署问题）：KlineReadPort 未注入。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");

        String eventId = args.get("event") == null ? "aigu_buy"
            : String.valueOf(args.get("event")).strip().toLowerCase(Locale.ROOT);
        if (!SingleStockEventStudy.EVENTS.contains(eventId)) {
            return ToolResult.failed("未知事件：" + eventId + "（可选："
                + String.join(", ", SingleStockEventStudy.EVENTS) + "）。");
        }

        LocalDate from, to;
        try {
            to = parseDateArg(args.get("to"));
            from = parseDateArg(args.get("from"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (to == null) to = lastTradingDay(MarketTime.today());
        if (from == null) from = to.minusYears(3);
        if (!to.isAfter(from)) return ToolResult.failed("截止日必须晚于起始日。");
        if (from.plusYears(MAX_YEARS).isBefore(to)) {
            return ToolResult.failed("区间过长（上限 " + MAX_YEARS + " 年）—— 请缩短，或分段跑。");
        }
        int maxEvents = intArg(args, "maxEvents", 20);
        if (maxEvents < 1) return ToolResult.failed("maxEvents 必须 >= 1。");
        if (maxEvents > 100) maxEvents = 100;

        List<KLineBar> bars;
        List<KLineBar> bench;
        try {
            // 回看 400 个自然日（≥60 根 + R4 形态窗口）；尾部 120 天覆盖 60 日的前向收益。
            bars = klines.query(code, Market.CN, KlinePeriod.DAILY,
                from.minusDays(400), to.plusDays(120));
            bench = klines.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
                from.minusDays(30), to.plusDays(120));
        } catch (RuntimeException e) {
            return ToolResult.failed("读取日线失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (bars.isEmpty()) {
            return ToolResult.failed("没有 " + code + " 的日线数据（代码不存在，或数据未覆盖 " + from + " ~ " + to + "）。");
        }
        if (bars.size() < 60) {
            return ToolResult.failed(code + " 可用日线只有 " + bars.size()
                + " 根（需要至少 60 根）。请缩短区间或先补数据。");
        }

        var study = SingleStockEventStudy.run(eventId, bars, bench, from, to);
        String name = code;
        if (stockIndex != null) {
            var identity = stockIndex.getIdentity(code);
            if (identity != null) name = identity.name();
        }

        var sb = new StringBuilder();
        sb.append("艾古信号研究：").append(code).append(" ").append(name)
            .append(" · ").append(eventLabel(eventId)).append("\n");
        sb.append("区间：").append(from).append(" ~ ").append(to)
            .append("｜可判定交易日 ").append(study.scanDays())
            .append("｜事件 ").append(study.events().size()).append(" 次\n");

        if (study.scanDays() == 0) {
            sb.append("\n区间内没有可判定的交易日：该票在此区间不足 60 根日线，或区间太短。");
            return ToolResult.ok(sb.toString());
        }
        if (study.events().isEmpty()) {
            sb.append("\n区间内没有触发该事件。可以换一个事件（如 aigu_buy）、放宽区间，"
                + "或先用 deep_diagnosis 看当前结构。");
            return ToolResult.ok(sb.toString());
        }

        sb.append("\n前向表现：\n");
        for (var s : study.stats()) {
            sb.append(s.horizon()).append(" 日：样本 ").append(s.samples())
                .append(" · 胜率 ").append(rate(s.winRate()))
                .append(" · 平均 ").append(pct(s.mean()))
                .append(" · 中位 ").append(pct(s.median()))
                .append(" · 平均超额 ").append(s.excessSamples() == 0 ? "—" : pct(s.meanExcess()))
                .append(" · 中位超额 ").append(s.excessSamples() == 0 ? "—" : pct(s.medianExcess()))
                .append('\n');
        }
        sb.append("20 日 MAE：平均 ").append(pct(study.meanMae()))
            .append(" · 中位 ").append(pct(study.medianMae()))
            .append("（样本 ").append(study.maeSamples()).append("）\n");

        int show = Math.min(maxEvents, study.events().size());
        var recent = study.events().subList(study.events().size() - show, study.events().size());
        sb.append("\n事件明细（最近 ").append(show).append(" 次，按时间升序）：\n");
        for (var e : recent) {
            sb.append(e.date()).append(" 收").append(price(e.close()))
                .append(" 强").append(Math.round(e.strength()))
                .append(" 止损").append(price(e.stopLoss())).append(" |")
                .append(" 5日").append(pct(e.fwd5()))
                .append(" 20日").append(pct(e.fwd20()));
            if (e.excess20() != null) sb.append("(超").append(pct(e.excess20())).append(")");
            sb.append(" 60日").append(pct(e.fwd60()))
                .append(" MAE20 ").append(pct(e.mae20())).append('\n');
        }
        if (study.events().size() > show) {
            sb.append("另有 ").append(study.events().size() - show).append(" 次较早事件未列出（已计入统计）。\n");
        }

        sb.append("\n说明：事件定义来自艾古规则引擎（与选股/诊断同源），只做历史描述，不构成预测；"
            + "收益按收盘价、未计费用与滑点；超额基准 000905"
            + (bench.isEmpty() ? "（当前缺基准日线，超额列不可用）" : "")
            + "；样本少时结论不稳健。");
        if ("r1".equals(eventId)) {
            sb.append("\nR1 是回避信号：正收益表示“事后看该回避错过了上涨”，负收益表示回避有效。");
        }
        return ToolResult.ok(sb.toString());
    }


    private static String eventLabel(String id) {
        return switch (id) {
            case "r1" -> "R1 空头震荡（回避信号）";
            case "r2" -> "R2 阳现反转买点";
            case "r3" -> "R3 洗盘结束买点";
            case "r4" -> "R4 双底确认买点";
            case "r5" -> "R5 三浪+逆击买点";
            case "r6" -> "R6 次新股买点";
            case "r7" -> "R7 强势延续买点";
            default -> "任意艾古买点（R2–R7）";
        };
    }

    private static LocalDate parseDateArg(Object raw) { return ToolArgs.parseDate(raw); }

    private static LocalDate lastTradingDay(LocalDate from) {
        LocalDate d = from;
        for (int i = 0; i < 10 && !TradingCalendar.isTradingDay(d, Market.CN); i++) {
            d = d.minusDays(1);
        }
        return d;
    }

    private static String normalizeCode(Object raw) { return ToolArgs.normalizeCode(raw); }

    private static Integer parseIntOrNull(Object raw) { return ToolArgs.intOrNull(raw); }

    private static int intArg(Map<String, Object> args, String key, int def) {
        return ToolArgs.intArg(args, key, def);
    }

    private static String pct(Double v) {
        return v == null || !Double.isFinite(v) ? "—"
            : String.format(Locale.ROOT, "%+.1f%%", v * 100);
    }

    private static String rate(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    private static String price(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.2f", v) : "—";
    }

    /**
     * 结果格式化 —— **只给决策需要的指标**，但两处必须防误读。
     *
     * <p>这两处都是实测踩出来的（agent 跑完一次空仓回测后自己发现"数字自相矛盾"）：
     * <ol>
     *   <li><b>0 笔成交时指标全是空仓默认值</b>（收益 0 / 回撤 0 / 夏普 0 / 胜率 0）。
     *       照常打印读起来像"策略很稳"，所以顶部必须明示"无统计意义"</li>
     *   <li><b>`alpha` 是 Jensen α（β 调整），不是"组合−基准"</b>。
     *       空仓时 β=0 → α ≈ −无风险利率（默认 2.5%），而简单超额是 +12% 级 ——
     *       两个数差十几个百分点。所以两个都印出来，并标明口径</li>
     * </ol>
     */
}
