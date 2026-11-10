package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.InvestStyleProfile;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.core.DiagnosisResult.AnalystReport;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.assess.core.AnalystRole;

/**
 * Generates a self-contained HTML report from a DiagnosisResult.
 * Can be opened in browser, printed, or saved as PDF.
 *
 * <p>排版策略：LLM 产出的文本按行做轻量结构化（①②编号/短横线列表/
 * {@code 标签: 值} 定义行渲染为对应块级元素，不再一整坨塞进 {@code <pre>}），
 * 失败哨兵文本（"…生成失败/字段缺失"）渲染为红色警示块 — 降级对读者可见。
 * 无任何外部资源，可离线打开与打印。
 */
public final class ReportGenerator {

    private ReportGenerator() {}

    private static String css() {
        return """
          :root{--ink:#1c2333;--sub:#68738a;--line:#e7eaf2;--bg:#f4f6fa;--card:#fff;
            --red:#d93025;--green:#188038;--amber:#b06000;--blue:#1a56b0}
          *{box-sizing:border-box}
          body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC',
            'Noto Sans CJK SC',system-ui,sans-serif;margin:0;background:var(--bg);color:var(--ink)}
          .wrap{max-width:920px;margin:0 auto;padding:28px 20px 60px}
          header.hero{background:linear-gradient(135deg,#20293f,#31405f);color:#fff;
            border-radius:16px;padding:26px 28px;margin-bottom:22px;box-shadow:0 6px 24px rgba(32,41,63,.25)}
          header.hero h1{margin:0 0 10px;font-size:26px;letter-spacing:.5px}
          .chips{display:flex;gap:8px;flex-wrap:wrap;font-size:12.5px}
          .chip{background:rgba(255,255,255,.14);border-radius:999px;padding:4px 12px}
          .verdict{display:flex;align-items:center;gap:18px;flex-wrap:wrap;margin-top:16px}
          .decision{padding:10px 30px;border-radius:12px;font-size:24px;font-weight:800;letter-spacing:2px}
          /* 决策色板 = 前端 DiagnosisPanel .dbox（A股红涨绿跌语义的仓位色） */
          .BUY{background:#ef53501f;color:#ff6b68;border:1px solid #ef535066}
          .OVERWEIGHT{background:#f0a0201f;color:#f8b850;border:1px solid #f0a02066}
          .HOLD{background:#88888822;color:#b8bec9;border:1px solid #88888855}
          .UNDERWEIGHT{background:#ff98001f;color:#ffb45e;border:1px solid #ff980066}
          .SELL{background:#26a69a1f;color:#5fd3c8;border:1px solid #26a69a66}
          .chip.mkt-cn{background:#f0a02033;color:#ffd28a}
          .chip.mkt-us{background:#2080f033;color:#9ec5ff}
          .chip.mkt-hk{background:#18a05833;color:#8fe0b0}
          .strategy .s-head{display:flex;align-items:baseline;gap:12px;flex-wrap:wrap}
          .strategy .s-head b{font-size:15px;color:#3a4763}
          .strategy .s-patron{font-size:12.5px;color:var(--sub)}
          .strategy .s-belief{margin:8px 0 4px;font-size:14px;line-height:1.8;color:#454f66;
            border-left:3px solid #f0a02080;padding-left:12px}
          .strategy .s-frame{margin:6px 0 10px;font-size:13px;color:var(--sub);line-height:1.7}
          .strategy .chips{font-size:12.5px}
          .s-chip{background:#eef2fb;border-radius:999px;padding:3px 11px;color:#3a4763}
          .meter{flex:1 1 220px;min-width:200px}
          .meter .lab{display:flex;justify-content:space-between;font-size:12px;color:#cbd4e4;margin-bottom:4px}
          .bar{height:8px;border-radius:6px;background:rgba(255,255,255,.18);overflow:hidden}
          .bar i{display:block;height:100%;background:linear-gradient(90deg,#7fb2ff,#4285f4)}
          section.card{background:var(--card);border:1px solid var(--line);border-radius:14px;
            padding:18px 22px;margin:14px 0;box-shadow:0 1px 3px rgba(28,35,51,.05)}
          h2{font-size:15.5px;margin:0 0 12px;display:flex;align-items:center;gap:8px;
            color:#3a4763;letter-spacing:.5px}
          h2 .ico{width:22px;height:22px;border-radius:7px;background:#eef2fb;display:inline-flex;
            align-items:center;justify-content:center;font-size:13px}
          .prose p{margin:8px 0;line-height:1.85;font-size:14px}
          .prose ol,.prose ul{margin:8px 0;padding-left:22px}
          .prose li{margin:6px 0;line-height:1.8;font-size:14px}
          .kv{margin:8px 0;border-left:3px solid #d7e0f2;padding:2px 0 2px 12px}
          .kv b{color:#3a4763;font-size:13px}
          .kv span{display:block;font-size:14px;line-height:1.8;margin-top:2px}
          .fail{background:#fdecea;border:1px solid #f5c6c0;border-radius:10px;
            padding:12px 16px;color:var(--red);font-size:14px;font-weight:600}
          .reason{line-height:1.9;font-size:14.5px}
          .grid{display:grid;grid-template-columns:1fr 1fr;gap:12px}
          @media(max-width:680px){.grid{grid-template-columns:1fr}}
          .analyst{border:1px solid var(--line);border-radius:12px;padding:12px 14px;background:#fbfcfe}
          .analyst .head{display:flex;align-items:center;gap:8px;font-weight:650;font-size:13.5px}
          .analyst .head .conf{margin-left:auto;color:var(--sub);font-weight:400;font-size:12px}
          .analyst .summary{color:#454f66;font-size:13px;line-height:1.75;margin-top:6px;white-space:pre-wrap}
          footer{color:var(--sub);font-size:12px;text-align:center;margin-top:26px}
          @media print{body{background:#fff}.wrap{padding:0}
            section.card{box-shadow:none;break-inside:avoid}header.hero{border-radius:0}}
        """;
    }

    /** 兼容入口：未指定策略/市场（旧调用与测试）。 */
    public static String toHtml(DiagnosisResult r) {
        return toHtml(r, null, com.jujin.agent.storage.Market.CN);
    }

    public static String toHtml(DiagnosisResult r, InvestStyleProfile style,
                                com.jujin.agent.storage.Market market) {
        StringBuilder body = new StringBuilder();
        body.append(hero(r, style, market));
        if (style != null) body.append(strategyCard(style));
        body.append(card("🎯", "投资决策", prose(r.reasoning(), false)));
        body.append(card("📋", "投资计划", prose(r.investmentPlan(), true)));
        body.append(card("⚡", "交易方案", prose(r.tradingPlan(), true)));
        body.append(card("⚠️", "核心风险", prose(r.risk(), false)));
        body.append(card("🚪", "退出计划", prose(r.exitPlan(), false)));
        body.append(card("🧾", "建仓方案", prose(r.stockholdersPlan(), true)));
        body.append(card("🔥", "风险辩论", prose(r.riskDebateSummary(), false)));
        body.append(card("⚖️", "多轮辩论", prose(r.debateSummary(), false)));
        body.append(card("🧭", "分析师报告", analystsHtml(r)));
        return """
            <!DOCTYPE html><html lang="zh"><head><meta charset="UTF-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>%1$s (%2$s) 诊股报告 · %3$s</title>
            <style>%4$s</style></head><body><div class="wrap">
            %5$s
            <footer>由 jujin-agent 诊股管线生成 · %6$s · 本报告为 AI 分析产物，不构成投资建议</footer>
            </div></body></html>
            """.formatted(
                esc(r.tickerName()), esc(r.ticker()), label(r.decision()),
                css(), body, esc(r.date()));
    }

    /**
     * 决策横幅 — 版式对齐前端 DiagnosisPanel 结论卡：决策大字（同套 .dbox 配色）、
     * 置信度/仓位进度条、市场与日期 chip、策略 chip。
     */
    private static String hero(DiagnosisResult r, InvestStyleProfile style,
                               com.jujin.agent.storage.Market market) {
        String mkt = switch (market) {
            case US -> "<span class=\"chip mkt-us\">美股</span>";
            case HK -> "<span class=\"chip mkt-hk\">港股</span>";
            default -> "<span class=\"chip mkt-cn\">A股</span>";
        };
        String styleChip = style == null ? ""
            : "<span class=\"chip\">🎯 " + esc(style.label()) + "</span>";
        return """
            <header class="hero">
              <h1>%1$s <small style="opacity:.65;font-size:16px">%2$s</small></h1>
              <div class="chips">%3$s<span class="chip">📅 %4$s</span>%5$s</div>
              <div class="verdict">
                <span class="decision %6$s">%7$s</span>
                <span class="meter">
                  <span class="lab"><i>置信度</i><i>%8$s%%</i></span>
                  <span class="bar"><i style="width:%8$s%%"></i></span>
                  <span class="lab" style="margin-top:8px"><i>建议仓位</i><i>%9$s%%</i></span>
                  <span class="bar"><i style="width:%9$s%%"></i></span>
                </span>
              </div>
            </header>
            """.formatted(
                esc(r.tickerName()), esc(r.ticker()), mkt, esc(r.date()), styleChip,
                r.decision().name(), label(r.decision()),
                meterPct(r.confidence()), meterPct(r.position()));
    }

    /** 策略卡 — 本报告所用的诊断口径：流派档案（核心理念/决策框架/上限/容差/周期/风格）。 */
    private static String strategyCard(InvestStyleProfile s) {
        var chips = new StringBuilder();
        chips.append("<span class=\"s-chip\">单票上限 ").append(s.risk().maxPositionPct()).append("%</span>")
            .append("<span class=\"s-chip\">止损容差 ").append(s.risk().stopLossTolerancePct()).append("%</span>")
            .append("<span class=\"s-chip\">持仓周期 ").append(esc(s.time().defaultHorizon())).append("</span>")
            .append("<span class=\"s-chip\">决策风格 ").append(esc(s.adviceStyle())).append("</span>");
        return """
            <section class="card strategy">
              <h2><span class="ico">🧭</span>诊断策略 · %1$s</h2>
              <div class="s-head"><b>%1$s</b><span class="s-patron">代表人物: %2$s</span></div>
              <p class="s-belief">%3$s</p>
              <p class="s-frame">%4$s</p>
              <div class="chips">%5$s</div>
            </section>
            """.formatted(
                esc(s.label()), esc(s.patron()), esc(s.coreBelief()),
                esc(s.decisionFrame()), chips);
    }

    /** 进度条宽度用整数百分比；数值异常时按 0 处理。 */
    private static String meterPct(java.math.BigDecimal v) {
        if (v == null || v.signum() < 0) return "0";
        int p = Math.min(100, v.intValue());
        return String.valueOf(p);
    }

    private static String card(String icon, String title, String contentHtml) {
        if (contentHtml.isBlank()) return "";
        return "<section class=\"card\"><h2><span class=\"ico\">" + icon + "</span>"
            + esc(title) + "</h2>" + contentHtml + "</section>";
    }

    /**
     * LLM 文本 → 结构化 HTML：按行解析，支持 ①②编号、"1)"数字列表、
     * "- "短横线列表、"标签: 值"定义行；失败哨兵文本单独成红色警示块。
     */
    private static String prose(String text, boolean labelRows) {
        if (text == null || text.isBlank()) return "";
        if (isFailureSentinel(text)) {
            return "<div class=\"fail\">⚠ " + esc(text.strip()) + "</div>";
        }
        StringBuilder html = new StringBuilder();
        StringBuilder ordered = null;   // 累积 ①/1) 列表
        StringBuilder unordered = null; // 累积 "- " 列表
        for (String raw : text.split("\\R", -1)) {
            String line = raw.strip();
            if (line.isEmpty()) { closeLists(html, ordered, unordered); ordered = null; unordered = null; continue; }
            String circled = circledItem(line);
            String numbered = numberedItem(line);
            String dashed = dashedItem(line);
            String[] kv = labelRows ? labelPair(line) : null;
            if (circled != null || numbered != null) {
                if (unordered != null) { flush(html, "ul", unordered); unordered = null; }
                if (ordered == null) ordered = new StringBuilder();
                ordered.append("<li>").append(esc(circled != null ? circled : numbered)).append("</li>");
            } else if (dashed != null) {
                if (ordered != null) { flush(html, "ol", ordered); ordered = null; }
                if (unordered == null) unordered = new StringBuilder();
                unordered.append("<li>").append(esc(dashed)).append("</li>");
            } else {
                closeLists(html, ordered, unordered); ordered = null; unordered = null;
                if (kv != null) {
                    html.append("<div class=\"kv\"><b>").append(esc(kv[0]))
                        .append("</b><span>").append(esc(kv[1])).append("</span></div>");
                } else {
                    html.append("<p>").append(esc(line)).append("</p>");
                }
            }
        }
        closeLists(html, ordered, unordered);
        return "<div class=\"prose\">" + html + "</div>";
    }

    private static void closeLists(StringBuilder html, StringBuilder ordered, StringBuilder unordered) {
        if (ordered != null) flush(html, "ol", ordered);
        if (unordered != null) flush(html, "ul", unordered);
    }

    private static void flush(StringBuilder html, String tag, StringBuilder items) {
        html.append("<").append(tag).append(">").append(items).append("</").append(tag).append(">");
    }

    /** ①-⑳ 开头的条目，去掉圈号（有序列表自带编号）。 */
    private static String circledItem(String line) {
        if (line.isEmpty()) return null;
        char c = line.charAt(0);
        if (c >= '①' && c <= '⑳') return line.substring(1).strip();
        return null;
    }

    private static String numberedItem(String line) {
        var m = java.util.regex.Pattern.compile("^(\\d{1,2})[.)、]\\s*(.+)$").matcher(line);
        return m.matches() && m.group(2).length() > 1 ? m.group(2) : null;
    }

    private static String dashedItem(String line) {
        return line.startsWith("- ") && line.length() > 2 ? line.substring(2).strip() : null;
    }

    /** "执行策略: xxx"/"入场: 分批5次 · 盘中回踩" → [标签, 值]（标签≤8字，值≥2字）。 */
    private static String[] labelPair(String line) {
        int idx = line.indexOf(": ");
        if (idx <= 0 || idx > 10) return null;
        String label = line.substring(0, idx);
        String value = line.substring(idx + 2).strip();
        if (value.length() < 2 || label.contains("。") || label.contains("，")) return null;
        return new String[] {label, value};
    }

    private static boolean isFailureSentinel(String text) {
        String t = text.strip();
        return t.startsWith("论点生成失败") || t.startsWith("投资计划生成失败")
            || t.startsWith("交易方案生成失败") || t.contains("生成失败:")
            || t.endsWith("生成失败") || t.startsWith("[") && t.contains("失败");
    }

    private static String analystsHtml(DiagnosisResult r) {
        StringBuilder sb = new StringBuilder("<div class=\"grid\">");
        for (AnalystReport a : r.analystReports()) {
            sb.append("<div class=\"analyst\"><div class=\"head\">")
              .append(sentimentDot(a.sentiment()))
              .append(esc(roleLabel(a.role())))
              .append("<span class=\"conf\">")
              .append(a.confidence() > 0 ? "置信 " + a.confidence() + "%" : "")
              .append("</span></div>")
              .append("<div class=\"summary\">").append(esc(a.summary())).append("</div></div>");
        }
        return sb.append("</div>").toString();
    }

    private static String sentimentDot(String s) {
        return "bullish".equals(s) ? "<span>🟢</span> "
            : "bearish".equals(s) ? "<span>🔴</span> " : "<span>🟡</span> ";
    }

    private static String label(Decision d) { return switch (d) {
        case BUY -> "买入"; case OVERWEIGHT -> "增持"; case HOLD -> "持有";
        case UNDERWEIGHT -> "减持"; case SELL -> "卖出"; }; }

    private static String roleLabel(String r) { return switch (r) {
        case AnalystRole.MARKET       -> "技术面";
        case AnalystRole.FUNDAMENTALS -> "基本面";
        case AnalystRole.SENTIMENT    -> "市场情绪";
        case AnalystRole.NEWS         -> "财经新闻";
        case AnalystRole.POLICY       -> "政策分析";
        case AnalystRole.LOCKUP       -> "解禁监控";
        case AnalystRole.HOT_MONEY     -> "游资追踪";
        default -> r; }; }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&","&amp;").replace("<","&lt;")
            .replace(">","&gt;").replace("\"","&quot;");
    }
}
