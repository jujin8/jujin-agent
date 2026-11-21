package com.jujin.agent.abilities.report;

import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 报告产出 —— `get_daily_briefing`（收盘简报）/ `write_report`（生成）/ `save_report`（存档）。
 *
 * <p><b>为什么生成与存档拆开</b>：中间夹着**一次用户决定**。合成一个带 persist 参数的工具，
 * 模型可能"顺手"传 true；拆开后落盘必须是独立的、有明确意图的调用。
 *
 * <p><b>为什么简报也在这里</b>：它同样是交付物，只是**结构固定**（每天同一形状）。
 * 结构固定是刻意的 —— 简报的价值在可扫读，让模型自由发挥第二天就变形了。
 *
 * <p><b>引用锚点与落盘解耦</b>：{@code sources[]} 始终随报告返回（当轮可见）。
 * 落盘可选，引用不可选。
 */
public final class ReportAbility implements Ability {

    private final ReportStore reports;
    private final com.jujin.agent.abilities.support.briefing.DailyBriefing briefing;

    @Inject
    public ReportAbility(ReportStore reports,
                         com.jujin.agent.abilities.support.briefing.DailyBriefing briefing) {
        this.reports = reports;
        this.briefing = briefing;
    }

    @Override public String id() { return "report"; }
    @Override public String name() { return "报告产出"; }
    @Override public String description() { return "生成分析报告与收盘简报，并按用户意愿存档"; }
    @Override public String whenToUse() { return "分析完成需要交付成文、或要一份收盘简报时"; }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(dailyBriefing(ctx), writeReport(ctx.accountId()), saveReport(ctx.accountId()),
            listReports(ctx.accountId()), readReport(ctx.accountId()));
    }

    // ── get_daily_briefing ──────────────────────────────────

    private Tool dailyBriefing(AbilityContext ctx) {
        return new Tool() {
            @Override public String name() { return "get_daily_briefing"; }
            @Override public String description() {
                return "生成当日收盘简报：大盘三指数、自选股逐只（现价/涨跌/高低/成交额/换手/量比/市值）、近 2 日公告。"
                    + "\n\n**结构固定**（每天同一形状，便于扫读）。**缺数据的字段直接省略** —— "
                    + "「换手 0.00%」和「换手未知」是两件事，前者会让人以为没人交易。"
                    + "\n\n适合：收盘后定时推送、用户问「今天怎么样」、写日报的第一段。";
            }
            @Override public String whenToUse() {
                return "用户问「今天大盘/自选怎么样」「来份收盘简报」，或定时任务到点时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "date", Map.of("type", "string", "description", "日期 yyyy-MM-dd（可选，默认最新交易日）"),
                    "max_codes", Map.of("type", "integer", "description", "最多展示几只自选股（默认 20）")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String date = args.get("date") == null ? null : String.valueOf(args.get("date"));
                int max = args.get("max_codes") instanceof Number n ? n.intValue() : 20;
                String out = briefing.build(ctx.accountId(),
                    date == null || date.isBlank() ? null : java.time.LocalDate.parse(date), max);
                // 简报会"缺数据就跳过本节"——那是部分可用，不是全成功
                if (out.contains("本节跳过") || out.contains("暂时取不到")) {
                    return new ToolResult(ToolStatus.PARTIAL, out, 0, 1, "部分数据源不可用");
                }
                return ToolResult.ok(out);
            }
        };
    }

    // ── write_report ────────────────────────────────────────

    Tool writeReport(String accountId) {
        return new Tool() {
            @Override public String name() { return "write_report"; }
            @Override public String description() {
                return "把分析结果写成一份报告（Markdown）。**只生成、不落盘**。"
                    + "生成后请询问用户是否要存档（存本地文件 / 是否让以后能搜到），"
                    + "用户明确要求才调用 save_report。"
                    + "sources 填你用到的来源 id（web_fetch / read_document / doc_search 返回的「来源：…」值），"
                    + "让结论可复核。";
            }
            @Override public String whenToUse() { return "分析完成、需要交付成文时；它只在内存生成，不落盘"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "title", Map.of("type", "string", "description", "报告标题"),
                    "markdown", Map.of("type", "string", "description", "报告正文（Markdown）"),
                    "sources", Map.of("type", "array", "description",
                        "引用来源 id 列表（如 WEB:https://… / UPLOAD:<sha256>）",
                        "items", Map.of("type", "string"))),
                    "required", List.of("title", "markdown"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String title = String.valueOf(args.get("title")).trim();
                String markdown = String.valueOf(args.get("markdown"));
                List<String> sources = asStringList(args.get("sources"));

                var d = reports.draft(accountId, title, markdown, sources);

                var sb = new StringBuilder();
                sb.append("报告已生成（未存档）。\n");
                sb.append("reportId：").append(d.reportId()).append("\n");
                sb.append("字符数：").append(markdown.length()).append("\n");
                if (!sources.isEmpty()) {
                    sb.append("引用来源：").append(sources.size()).append(" 条\n");
                }
                sb.append("\n---\n\n").append(markdown).append("\n\n---\n");
                sb.append("请询问用户是否要存档：存本地文件（save_report）"
                    + "，以及是否同时进检索（index=true，以后能用 doc_search 搜到）。");
                return sb.toString();
            }
        };
    }

    // ── save_report ─────────────────────────────────────────

    Tool saveReport(String accountId) {
        return new Tool() {
            @Override public String name() { return "save_report"; }
            @Override public String description() {
                return "把**用户明确要求存档**的报告落到本地（可同时进检索）。"
                    + "必须在用户表达存档意愿后调用；用户没要求就不要调。"
                    + "reportId 用 write_report 返回的值，不要自己编。";
            }
            @Override public String whenToUse() { return "**只有用户明确说「存一下」之后**才调用"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "reportId", Map.of("type", "string", "description", "write_report 返回的 reportId"),
                    "index", Map.of("type", "boolean", "description",
                        "是否同时登记进本地检索（默认 false）")),
                    "required", List.of("reportId"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = String.valueOf(args.get("reportId")).trim();
                boolean index = Boolean.TRUE.equals(args.get("index"))
                    || "true".equalsIgnoreCase(String.valueOf(args.get("index")));
                try {
                    var saved = reports.save(accountId, id, index);
                    var sb = new StringBuilder("报告已存档：\n");
                    sb.append("Markdown：").append(ReportStore.fileName(saved.mdKey())).append("\n");
                    sb.append("HTML：").append(ReportStore.fileName(saved.htmlKey())).append("\n");
                    sb.append("已进检索：").append(saved.indexed() ? "是（以后可用 doc_search 搜到）" : "否");
                    if (!saved.unknownSources().isEmpty()) {
                        // 引用不存在的来源：告警但不阻断 —— 报告本身仍有价值，但要能纠正
                        sb.append("\n注意：以下引用在本地找不到对应来源，可能已失效或填错：")
                            .append(String.join(", ", saved.unknownSources()));
                    }
                    return ToolResult.ok(sb.toString());
                } catch (java.io.IOException e) {
                    return ToolResult.failed("存档失败：" + e.getMessage());
                }
            }
        };
    }

    // ── list_reports ────────────────────────────────────────

    Tool listReports(String accountId) {
        return new Tool() {
            @Override public String name() { return "list_reports"; }
            @Override public String description() {
                return "列出当前账户已存档的报告（reportId/标题/是否进检索/创建时间，按时间倒序）。"
                    + "只读；不分页，limit 默认 20、最大 50。";
            }
            @Override public String whenToUse() {
                return "用户问「我之前存过哪些报告」「找一下那份报告」时；先用它拿 reportId";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "limit", Map.of("type", "integer", "description", "最多显示几条（默认 20，最大 50）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                int limit = args.get("limit") instanceof Number n ? n.intValue() : 20;
                if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
                boolean clamped = limit > 50;
                if (clamped) limit = 50;
                List<ReportStore.ReportEntry> entries;
                try {
                    entries = reports.entries(accountId);
                } catch (RuntimeException e) {
                    return ToolResult.failed("读取报告索引失败：" + e.getMessage());
                }
                if (entries.isEmpty()) {
                    return ToolResult.ok("当前账户还没有已存档的报告（write_report 生成、save_report 用户确认后才会出现）。");
                }
                int total = entries.size();
                int show = Math.min(limit, total);
                var sb = new StringBuilder("已存档报告：共 ").append(total).append(" 条")
                    .append(total > show ? "，显示最近 " + show + " 条" : "")
                    .append(clamped ? "（limit 超过 50 已截断）" : "").append("\n");
                for (int i = 0; i < show; i++) {
                    var e = entries.get(i);
                    sb.append("- ").append(e.reportId()).append("｜").append(e.title())
                        .append("｜").append(e.indexed() ? "已进检索" : "未进检索")
                        .append("｜").append(e.createdAt()).append('\n');
                }
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

    // ── read_report ─────────────────────────────────────────

    Tool readReport(String accountId) {
        return new Tool() {
            @Override public String name() { return "read_report"; }
            @Override public String description() {
                return "读取当前账户某份已存档报告的 Markdown 正文（只读，不落盘、不修改）。"
                    + "\n\n正文过长会截断并明确标注；max_chars 默认 12000、最大 30000。"
                    + "报告不存在或正文缺失时明确失败。";
            }
            @Override public String whenToUse() {
                return "用户要「把那份报告发我/念一下/看看正文」，或要基于旧报告继续分析时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.STATIC;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "reportId", Map.of("type", "string", "description", "list_reports 返回的 reportId"),
                    "max_chars", Map.of("type", "integer",
                        "description", "最多返回多少字符（默认 12000，最大 30000）")),
                    "required", List.of("reportId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return readReportResult(accountId, args);
            }
        };
    }

    private ToolResult readReportResult(String accountId, Map<String, Object> args) {
        String id = args.get("reportId") == null ? null : String.valueOf(args.get("reportId")).strip();
        if (id == null || id.isBlank()) return ToolResult.failed("缺少 reportId。");
        int maxChars = args.get("max_chars") instanceof Number n ? n.intValue() : 12_000;
        if (maxChars < 1) return ToolResult.failed("max_chars 必须 >= 1。");
        boolean clamped = maxChars > 30_000;
        if (clamped) maxChars = 30_000;

        List<ReportStore.ReportEntry> entries;
        try {
            entries = reports.entries(accountId);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取报告索引失败：" + e.getMessage());
        }
        var entry = entries.stream().filter(e -> e.reportId().equals(id)).findFirst().orElse(null);
        if (entry == null) {
            return ToolResult.failed("没有报告 reportId=" + id
                + "（当前账户只有 " + entries.size() + " 份；用 list_reports 查看）。");
        }
        byte[] body;
        try {
            body = reports.bodyOf(accountId, entry.mdKey()).orElse(null);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取报告正文失败：" + e.getMessage());
        }
        if (body == null || body.length == 0) {
            return ToolResult.failed("报告正文缺失（reportId=" + id + "，mdKey=" + entry.mdKey()
                + "）；索引还在但文件可能已被清理。");
        }
        String text = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        int total = text.length();
        boolean truncated = total > maxChars;
        String content = truncated ? text.substring(0, maxChars) : text;

        var sb = new StringBuilder();
        sb.append("报告：").append(entry.title()).append("（").append(entry.reportId()).append("）")
            .append("｜创建 ").append(entry.createdAt())
            .append("｜").append(entry.indexed() ? "已进检索" : "未进检索").append("\n");
        sb.append("字符数：").append(total).append("\n\n");
        sb.append(content);
        if (truncated) {
            sb.append("\n\n…（已截断：共 ").append(total).append(" 字符，仅显示前 ")
                .append(maxChars).append("；可用 max_chars 最大 30000 继续读）");
        }
        if (clamped) sb.append("\n（max_chars 超过 30000 已截断）");
        return ToolResult.ok(sb.toString());
    }

    // ── helpers ─────────────────────────────────────────────

    private static List<String> asStringList(Object raw) {
        var out = new ArrayList<String>();
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o).trim());
            }
        } else if (raw != null && !String.valueOf(raw).isBlank()) {
            for (String s : String.valueOf(raw).split("[,，\\s]+")) {
                if (!s.isBlank()) out.add(s.trim());
            }
        }
        return out;
    }
}
