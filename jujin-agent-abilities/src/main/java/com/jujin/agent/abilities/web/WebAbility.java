package com.jujin.agent.abilities.web;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.fetch.SsrfGuard;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 网络与文档工具 —— `web_fetch` / `doc_search`（＋ `web_search` 待接 provider）。
 *
 * <p>三者都是 {@link com.jujin.agent.runtime.core.CostTier#FREE}（零 LLM），所以它们在
 * **分层收敛里属于侦察层**：agent 应该先用它们把范围缩小，再决定要不要花 HEAVY 档。
 *
 * <p>共同纪律：**失败要说清是哪种失败**。
 * URL 被安全闸拒绝抓取超时语料里没命中索引读不出来是四件事，
 * 回给模型的话必须不同 —— 否则它会把"抓不到"当成"这事没发生"。
 */
public final class WebAbility implements com.jujin.agent.runtime.tool.Ability {

    private final WebFetcher fetcher;
    private final DocumentStore docs;
    private final DocSearchStore search;

    @Inject
    public WebAbility(WebFetcher fetcher, DocumentStore docs, DocSearchStore search) {
        this.fetcher = fetcher;
        this.docs = docs;
        this.search = search;
    }

    /** 把三个工具注册进给定注册表。 */
    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "web"; }
    @Override public String name() { return "网络与检索"; }
    @Override public String description() { return "抓取网页、搜索外部信息、检索本地语料"; }
    @Override public String whenToUse() { return "需要外部事实或翻自己的历史积累时"; }


    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return java.util.List.of(webFetch(), docSearch(), webSearch());
    }


public void registerInto(ToolRegistry reg) {
        reg.register(webFetch());
        reg.register(docSearch());
        reg.register(webSearch());
    }

    // ── web_fetch ───────────────────────────────────────────

    Tool webFetch() {
        return new Tool() {
            @Override public String name() { return "web_fetch"; }
            @Override public String description() {
                return "抓取一个网页并抽取正文（返回纯文本 + 来源锚点）。用于读政策原文、研报页、公告页、行业数据。只允许公网 http/https。";
            }
            @Override public String whenToUse() { return "已知具体 URL（政策原文、公告页、研报页）时用它；不知道 URL 先用搜索"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.NETWORK; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "url", Map.of("type", "string", "description", "完整 URL，必须含 http:// 或 https://"),
                    "timeoutSec", Map.of("type", "integer", "description", "超时秒数（可选，默认 30，上限 120）")),
                    "required", List.of("url"));
            }
            @Override public String invoke(Map<String, Object> args) {
                String url = String.valueOf(args.get("url")).trim();
                int timeoutSec = args.get("timeoutSec") instanceof Number n ? n.intValue() : 30;

                // 安全闸先于任何网络动作：被拒时把**原因**回给模型（它据此换 URL 或改用搜索）
                var verdict = SsrfGuard.check(url);
                if (!verdict.allowed()) {
                    return "抓取被拒绝：" + verdict.reason()
                        + "（只允许公网 http/https；内网、本机、云元数据地址一律拒绝）";
                }
                try {
                    var r = fetcher.fetch(url, Duration.ofSeconds(Math.max(1, timeoutSec)));
                    if (r.status() >= 400) {
                        return "抓取失败：HTTP " + r.status() + "（" + url + "）";
                    }
                    if (r.text() == null || r.text().isBlank()) {
                        return "抓取到了但正文为空（可能是脚本渲染页面或二进制内容）：" + r.url();
                    }
                    // 物化：抓一次留一份，报告可复核、下次可检索
                    var ref = docs.materialize(DocumentStore.Kind.WEB, r.url(), r.title(),
                        r.text(), r.truncated(), null);

                    var sb = new StringBuilder();
                    if (r.title() != null && !r.title().isBlank()) sb.append("标题：").append(r.title()).append("\n");
                    sb.append("来源：").append(ref.id()).append("\n");
                    sb.append("字符数：").append(ref.chars());
                    if (ref.truncated()) sb.append("（**已截断**，原文更长 —— 结论请只基于给出的部分**）");
                    sb.append("\n\n");
                    sb.append(r.text());
                    return sb.toString();
                } catch (IllegalArgumentException e) {
                    return "抓取被拒绝：" + e.getMessage();
                } catch (java.io.IOException e) {
                    return "抓取失败（网络/超时）：" + e.getMessage() + "（" + url + "）";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "抓取被中断（" + url + "）";
                }
            }
        };
    }

    // ── doc_search ──────────────────────────────────────────

    Tool docSearch() {
        return new Tool() {
            @Override public String name() { return "doc_search"; }
            @Override public String description() {
                return "在**本地已积累**的语料里全文检索：抓取过的网页、用户投喂的文档、系统报告。"
                    + "用于回答我以前怎么判断的那份研报里怎么说。与 web_search（搜外部）互补。";
            }
            @Override public String whenToUse() { return "用户问「我以前怎么判断的/那份研报里怎么说」，即翻自己的积累"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string", "description", "关键词或短语"),
                    "limit", Map.of("type", "integer", "description", "返回条数（可选，默认 5）"),
                    "from", Map.of("type", "string", "description", "起始日期 YYYY-MM-DD（可选）"),
                    "to", Map.of("type", "string", "description", "截止日期 YYYY-MM-DD（可选）")),
                    "required", List.of("query"));
            }
            @Override public String invoke(Map<String, Object> args) {
                String query = String.valueOf(args.get("query")).trim();
                int limit = args.get("limit") instanceof Number n ? n.intValue() : 5;
                var from = parseDate(args.get("from"));
                var to = parseDate(args.get("to"));

                var result = search.search(query, Math.max(1, limit), from, to, null);
                if (result.failed()) {
                    // 检索失败要明说，不能与"没命中"混同
                    return "检索失败：" + result.note() + "（这不代表没有相关资料）";
                }
                if (result.hits().isEmpty()) {
                    return result.note() != null ? result.note() : "没有命中";
                }
                var sb = new StringBuilder("在本地语料中找到 " + result.hits().size() + " 条：\n");
                for (var h : result.hits()) {
                    sb.append("\n【").append(h.source()).append("】").append(h.uri()).append("\n");
                    if (h.title() != null && !h.title().isBlank()) sb.append("标题：").append(h.title()).append("\n");
                    sb.append("日期：").append(h.publishedAt() != null ? h.publishedAt() : h.fetchedAt()).append("\n");
                    sb.append("摘要：").append(h.snippet()).append("\n");
                }
                return sb.toString().trim();
            }
        };
    }

    // ── web_search（provider 未接时的显式降级）────────────────

    Tool webSearch() {
        return new Tool() {
            @Override public String name() { return "web_search"; }
            @Override public String description() {
                return "搜索公开网络（外部信息，非本地语料）。用于查最新政策/新闻/行业数据。"
                    + "如果返回未配置，请改用 search_news（财经新闻源）或 web_fetch（已知 URL）。";
            }
            @Override public String whenToUse() { return "需要外部最新信息但不知道具体 URL 时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.NETWORK; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string", "description", "查询词"),
                    "limit", Map.of("type", "integer", "description", "结果数（可选，默认 8）")),
                    "required", List.of("query"));
            }
            @Override public String invoke(Map<String, Object> args) {
                // provider 尚未接入：**显式降级**，并给出替代路径。
                // 静默返回空会让模型以为"网上没有这消息"——这是最危险的假阴性。
                return "web_search 未配置 provider（外部搜索服务未接入）。"
                    + "替代方案：用 search_news 查财经新闻源，或用 web_fetch 直接抓已知 URL。";
            }
        };
    }

    // ── helpers ─────────────────────────────────────────────

    private static java.time.LocalDate parseDate(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        try {
            return java.time.LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
