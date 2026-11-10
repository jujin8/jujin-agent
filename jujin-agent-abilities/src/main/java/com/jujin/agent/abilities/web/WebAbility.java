package com.jujin.agent.abilities.web;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.fetch.SsrfGuard;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.content.search.SearchQuery;
import com.jujin.agent.content.search.SiteRegistry;
import com.jujin.agent.content.search.WebSearch;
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
    private final WebSearch webSearch;
    private final SiteRegistry sites;

    @Inject
    public WebAbility(WebFetcher fetcher, DocumentStore docs, DocSearchStore search,
                      WebSearch webSearch, SiteRegistry sites) {
        this.fetcher = fetcher;
        this.docs = docs;
        this.search = search;
        this.webSearch = webSearch;
        this.sites = sites;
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
                    "url", Map.of("type", "string", "description", "完整 URL（与 site 二选一）"),
                    "siteId", Map.of("type", "string", "description",
                        "站点配方 id（与 url 二选一；**不是域名**）：" + String.join(" / ", sites.ids())),
                    "params", Map.of("type", "object", "description",
                        "站点参数，如 {\"q\":\"央行降准\"} —— 参数名按站点定，写错会直接报错"),
                    "timeoutSec", Map.of("type", "integer", "description", "超时秒数（可选，默认 30，上限 120）")),
                    "required", List.of());
            }
            @Override public String invoke(Map<String, Object> args) {
                int timeoutSec = args.get("timeoutSec") instanceof Number n ? n.intValue() : 30;
                String url;
                if (args.get("siteId") != null) {
                    String siteId = String.valueOf(args.get("siteId")).trim();
                    var spec = sites.find(siteId).orElse(null);
                    if (spec == null) {
                        // 站点没配方不等于没路走：退化成 cindy 式的两条常规路径。
                        // 模板只是"省一步"的糖，不该成为阻塞。
                        return "没有站点配方：" + siteId + "（可用：" + String.join(" / ", sites.ids())
                            + "）。两条常规路径：" +
                            "① 已知页面地址 → 直接传 url；" +
                            "② 只知道站点和关键词 → 先 web_search（site=\"" + siteId + "\"）拿到链接，再对返回的 url 调本工具。";
                    }
                    var params = new java.util.LinkedHashMap<String, String>();
                    if (args.get("params") instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> params.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
                    }
                    try {
                        url = spec.resolve(params);
                    } catch (IllegalArgumentException e) {
                        return "站点参数有误：" + e.getMessage();
                    }
                } else if (args.get("url") != null) {
                    url = String.valueOf(args.get("url")).trim();
                } else {
                    return "需要 url，或 site + params 其中之一。";
                }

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
                    String suspect = boilerplateReason(r.text());
                    if (suspect != null) {
                        // 200 但没正文是最坏的一种"成功"：模型会把反爬页当资料用。
                        // 不拦，但必须说出来 —— 它据此换来源比拿到错资料强。
                        sb.append("⚠️ 正文可疑：").append(suspect).append("\n");
                    }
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

    /** 抓到的是反爬页 / JS 外壳还是正文？返回原因，正常返回 null。 */
    static String boilerplateReason(String text) {
        if (text == null || text.isBlank()) return "正文为空（可能是脚本渲染页面或二进制内容）";
        String t = text.trim();
        String head = t.substring(0, Math.min(400, t.length()));
        String lower = head.toLowerCase(java.util.Locale.ROOT);
        for (String marker : new String[]{"安全验证", "人机验证", "验证码", "访问受限", "请稍后重试",
                "captcha", "enable javascript", "需要启用 javascript", "javascript is required"}) {
            if (lower.contains(marker)) {
                return "命中反爬/验证页特征「" + marker + "」—— 换来源，或改用 web_search 拿别的链接";
            }
        }
        // 极短正文几乎都不是文章：要么被拦，要么是 JS 空壳
        if (t.length() < 200) {
            return "正文只有 " + t.length() + " 字符，多半不是文章正文；前 80 字：" + head.replace('\n', ' ')
                .substring(0, Math.min(80, head.length()));
        }
        return null;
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
                    "limit", Map.of("type", "integer", "description", "结果数（可选，默认 8，上限 20）"),
                    "site", Map.of("type", "string", "description",
                        "限定**域名**（可选，如 gov.cn / eastmoney.com）—— 只要该站的结果。"
                            + "注意：这里是域名，不是 web_fetch 的站点配方 id")),
                    "required", List.of("query"));
            }
            @Override public String invoke(Map<String, Object> args) {
                String term = String.valueOf(args.get("query")).trim();
                int limit = args.get("limit") instanceof Number n ? n.intValue() : SearchQuery.DEFAULT_COUNT;
                String site = args.get("site") == null ? null : String.valueOf(args.get("site"));

                var result = webSearch.search(SearchQuery.of(term, limit, site));
                if (result.failed()) {
                    // 未配置 / 鉴权失败 / 限流 —— 三种都要说清，并给替代路径。
                    // 静默返回空会让模型以为"网上没有这消息"，那是最危险的假阴性。
                    return result.note();
                }
                if (result.isEmpty()) {
                    return "没有命中结果（provider=" + result.provider() + "）。"
                        + "可以换关键词、去掉 site 限定，或改用 web_fetch 直接抓已知 URL。";
                }
                var sb = new StringBuilder();
                sb.append("来源：外部搜索（").append(result.provider()).append("），共 ")
                    .append(result.hits().size()).append(" 条；需要全文时用 web_fetch 抓 url。\n");
                int i = 1;
                for (var h : result.hits()) {
                    sb.append('\n').append(i++).append(". ").append(h.title()).append('\n')
                      .append("   ").append(h.url()).append('\n');
                    if (h.snippet() != null && !h.snippet().isBlank()) {
                        sb.append("   ").append(h.snippet()).append('\n');
                    }
                }
                return sb.toString().trim();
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
