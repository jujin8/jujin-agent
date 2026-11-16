package com.jujin.agent.abilities.web;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.fetch.ContentQuality;
import com.jujin.agent.content.fetch.SsrfGuard;
import com.jujin.agent.content.search.SearchQuery;
import com.jujin.agent.content.search.SiteRegistry;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.evidence.Evidence;
import com.jujin.agent.storage.evidence.EvidenceGateway;
import com.jujin.agent.storage.evidence.EvidenceLedger;
import com.jujin.agent.storage.evidence.EvidenceQuery;
import com.jujin.agent.storage.evidence.EvidenceResult;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.storage.evidence.EvidenceStatus;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网络与文档工具 —— `web_search` / `web_fetch` / `doc_search`。
 *
 * <h2>它们只是证据源的"视图"</h2>
 * 三个工具全部经 {@link EvidenceGateway} 取证据，不再各自直连 {@code WebSearch} /
 * {@code FetchChannel} / {@code DocSearchStore}：
 * <ul>
 *   <li>前视防护、"未配置"判定由网关统一做（工具层只管把结果说清楚）；</li>
 *   <li>换检索算法（关键字 → 向量）或换搜索/抓取 provider，工具与提示词一字不改；</li>
 *   <li>失败分类在网关是枚举（{@link EvidenceStatus}），工具据此说四种不同的话。</li>
 * </ul>
 *
 * <p>共同纪律：**失败要说清是哪种失败**。URL 被安全闸拒绝 / 抓取超时 / 语料没命中 / 索引读不出来
 * 是四件事，回给模型的话必须不同 —— 否则它会把"抓不到"当成"这事没发生"。
 */
public final class WebAbility implements com.jujin.agent.runtime.tool.Ability,
        com.jujin.agent.storage.evidence.EvidenceAwareAbility {

    /** 三个证据源的 id（与 {@code content.evidence} 里的实现一致）。 */
    static final String SRC_SEARCH = "web:search";
    static final String SRC_FETCH = "web:fetch";
    static final String SRC_DOCS = "local:docs";
    /** 财经新闻源（免费、总是可用）—— `web_search` 在没有通用搜索时的第一顺位降级。 */
    static final String SRC_NEWS = "news:finance";

    private final EvidenceGateway evidence;
    private final SiteRegistry sites;
    private final DocumentStore docs;

    @Inject
    public WebAbility(EvidenceGateway evidence, SiteRegistry sites, DocumentStore docs) {
        this.evidence = evidence;
        this.sites = sites;
        this.docs = docs;
    }

    /**
     * 测试/离线场景的便捷构造：用三个现成的实现拼一个网关。
     *
     * <p>保留它是因为工具的行为（措辞、失败分类）与"网关怎么装配"无关 ——
     * 测试只想钉前者。
     */
    public WebAbility(com.jujin.agent.content.search.WebSearch webSearch,
                      com.jujin.agent.content.fetch.FetchChannel channel,
                      DocSearchStore search, SiteRegistry sites, DocumentStore docs) {
        this(new EvidenceGateway(List.of(
                new com.jujin.agent.content.evidence.WebSearchSource(webSearch),
                new com.jujin.agent.content.evidence.WebFetchSource(channel),
                new com.jujin.agent.content.evidence.LocalCorpusSource(search))),
            sites, docs);
    }

    @Override public String id() { return "web"; }
    @Override public String name() { return "网络与检索"; }
    @Override public String description() { return "抓取网页、搜索外部信息、检索本地语料"; }
    @Override public String whenToUse() { return "需要外部事实或翻自己的历史积累时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return toolsFor(ctx, null);
    }

    /** 带 run 级账本的工具面：证据编号跨调用连续（PM/chat agent 走这条）。 */
    @Override
    public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx,
                                         EvidenceLedger ledger) {
        String accountId = ctx.accountId();
        return java.util.List.of(webFetch(accountId, ledger), docSearch(accountId, ledger),
            webSearch(accountId, ledger));
    }

    public void registerInto(ToolRegistry reg, String accountId) {
        registerInto(reg, null, accountId);
    }

    public void registerInto(ToolRegistry reg, EvidenceLedger ledger, String accountId) {
        reg.register(webFetch(accountId, ledger));
        reg.register(docSearch(accountId, ledger));
        reg.register(webSearch(accountId, ledger));
    }

    // ── web_fetch ───────────────────────────────────────────

    Tool webFetch(String accountId, EvidenceLedger ledger) {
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

            @Override public ToolResult invoke(Map<String, Object> args) {
                String url = resolveUrl(args);
                if (url.startsWith("没有站点配方：") || url.startsWith("站点参数有误：")
                        || url.startsWith("需要 url")) {
                    return ToolResult.failed(url);          // 参数问题，直接回给模型
                }
                // 安全闸先于任何网络动作：被拒时把**原因**回给模型（它据此换 URL 或改用搜索）
                var verdict = SsrfGuard.check(url);
                if (!verdict.allowed()) {
                    return ToolResult.failed("抓取被拒绝：" + verdict.reason()
                        + "（只允许公网 http/https；内网、本机、云元数据地址一律拒绝）");
                }
                var r = evidence.retrieve(SRC_FETCH, EvidenceQuery.structured(Map.of("url", url)), scope(), ledger);
                return switch (r.status()) {
                    case OK -> ToolResult.ok(formatFetched(accountId, r.items().get(0)));
                    case BLOCKED -> ToolResult.failed("抓取被拒绝：" + r.note());
                    case EMPTY -> ToolResult.failed(
                        "抓取到了但正文为空（可能是脚本渲染页面或二进制内容）：" + url);
                    case TIMEOUT -> ToolResult.failed(
                        "抓取失败（网络/超时）：" + r.note() + "（" + url + "）");
                    case AUTH, RATE_LIMIT, BAD_RESPONSE -> ToolResult.failed(
                        "抓取失败：" + r.note() + "（" + url + "）");
                    case NOT_CONFIGURED -> ToolResult.failed("抓取通道未就绪：" + r.note());
                };
            }
        };
    }

    /** url 或 siteId(+params) → 完整 URL；出错时返回可直接回给模型的一句话。 */
    private String resolveUrl(Map<String, Object> args) {
        if (args.get("siteId") != null) {
            String siteId = String.valueOf(args.get("siteId")).trim();
            var spec = sites.find(siteId).orElse(null);
            if (spec == null) {
                // 站点没配方不等于没路走：退化成两条常规路径。模板只是"省一步"的糖。
                return "没有站点配方：" + siteId + "（可用：" + String.join(" / ", sites.ids())
                    + "）。两条常规路径：① 已知页面地址 → 直接传 url；"
                    + "② 只知道站点和关键词 → 先 web_search（site=\"" + siteId + "\"）拿到链接，再对返回的 url 调本工具。";
            }
            var params = new LinkedHashMap<String, String>();
            if (args.get("params") instanceof Map<?, ?> m) {
                m.forEach((k, v) -> params.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
            }
            try {
                return spec.resolve(params);
            } catch (IllegalArgumentException e) {
                return "站点参数有误：" + e.getMessage();
            }
        }
        if (args.get("url") != null) return String.valueOf(args.get("url")).trim();
        return "需要 url，或 site + params 其中之一。";
    }

    private String formatFetched(String accountId, Evidence e) {
        // 物化：抓一次留一份，报告可复核、下次可检索
        var ref = docs == null ? null
            : docs.materialize(accountId, DocumentStore.Kind.WEB, e.uri(), e.title(),
                e.text(), e.truncated(), null);
        var sb = new StringBuilder();
        String suspect = ContentQuality.boilerplateReason(e.text());
        if (suspect != null) {
            // 200 但没正文是最坏的一种"成功"：模型会把反爬页当资料用。
            sb.append("⚠️ 正文可疑：").append(suspect).append("\n");
        }
        sb.append("[").append(label(e)).append("] ");
        if (!e.title().isBlank()) sb.append(e.title());
        sb.append("\n");
        if (ref != null) {
            sb.append("来源：").append(ref.id()).append("\n");
            sb.append("字符数：").append(ref.chars());
            if (ref.truncated()) sb.append("（**已截断**，原文更长 —— 结论请只基于给出的部分**）");
        } else if (e.truncated()) {
            sb.append("（**已截断**，原文更长）");
        }
        sb.append("\n\n").append(e.text());
        return sb.toString();
    }

    // ── doc_search ──────────────────────────────────────────

    Tool docSearch(String accountId, EvidenceLedger ledger) {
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

            @Override public ToolResult invoke(Map<String, Object> args) {
                String query = String.valueOf(args.get("query")).trim();
                int limit = args.get("limit") instanceof Number n ? n.intValue() : 5;
                var structured = new LinkedHashMap<String, String>();
                structured.put("accountId", accountId);
                putIfPresent(structured, "from", args.get("from"));
                putIfPresent(structured, "to", args.get("to"));

                var r = evidence.retrieve(SRC_DOCS,
                    new EvidenceQuery(query, structured, Math.max(1, limit)), scope(), ledger);
                if (r.status() == EvidenceStatus.BAD_RESPONSE) {
                    // 检索失败要明说，不能与"没命中"混同
                    return ToolResult.failed("检索失败：" + r.note() + "（这不代表没有相关资料）");
                }
                if (r.status() == EvidenceStatus.NOT_CONFIGURED) {
                    return ToolResult.failed("未配置：" + r.note());
                }
                if (r.items().isEmpty()) {
                    return ToolResult.ok(r.note() != null ? r.note() : "没有命中");
                }

                var sb = new StringBuilder("在本地语料中找到 " + r.items().size() + " 条（引用时用 [E#]）：\n");
                for (var e : r.items()) {
                    sb.append("\n[").append(label(e)).append("]【")
                      .append(e.authority() == null ? "LOCAL" : e.authority()).append("】")
                      .append(e.uri()).append("\n");
                    if (!e.title().isBlank()) sb.append("标题：").append(e.title()).append("\n");
                    if (e.dated() != null) sb.append("日期：").append(e.dated()).append("\n");
                    if (e.note() != null) sb.append("原文：").append(e.note()).append("\n");
                    sb.append("摘要：").append(e.text()).append("\n");
                }
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

    // ── web_search ──────────────────────────────────────────

    Tool webSearch(String accountId, EvidenceLedger ledger) {
        return new Tool() {
            @Override public String name() { return "web_search"; }
            @Override public String description() {
                return "搜索公开网络（外部信息，非本地语料）。用于查最新政策/新闻/行业数据。"
                    + "未配置搜索 API 时会自动抓内置 Bing 搜索页兜底（正文带导航噪声，会明确标注）；"
                    + "配置 WEBSEARCH_PROVIDER=deepseek|tavily|brave 可换成结构化结果。";
            }
            @Override public String whenToUse() { return "需要外部最新信息但不知道具体 URL 时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.NETWORK; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.NEWS;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string", "description", "查询词"),
                    "limit", Map.of("type", "integer", "description", "结果数（可选，默认 8，上限 20）"),
                    "site", Map.of("type", "string", "description",
                        "限定**域名**（可选，如 gov.cn / eastmoney.com）—— 只要该站的结果。"
                            + "注意：这里是域名，不是 web_fetch 的站点配方 id")),
                    "required", List.of("query"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String term = String.valueOf(args.get("query")).trim();
                int limit = args.get("limit") instanceof Number n ? n.intValue() : SearchQuery.DEFAULT_COUNT;
                String site = args.get("site") == null ? null : String.valueOf(args.get("site"));
                var structured = new LinkedHashMap<String, String>();
                if (site != null) structured.put("site", site);

                var r = evidence.retrieve(SRC_SEARCH,
                    new EvidenceQuery(term, structured, limit), scope(), ledger);
                if (r.status() == EvidenceStatus.NOT_CONFIGURED) {
                    // 没配通用搜索：先落到**财经新闻源**（免费、带日期与来源、结构化），
                    // 再落到抓 Bing 搜索页（零 key，但正文带噪声）。免费且结构化的排在抓页面之前。
                    // 配了 provider 就**不**兜底 —— 鉴权/限流失败要说清，不在背后换更差的路。
                    var news = evidence.retrieve(SRC_NEWS,
                        new EvidenceQuery(term, Map.of(), limit), scope(), ledger);
                    if (news.usable()) return ToolResult.ok(formatNews(news));
                    return siteSearchFallback(accountId, term, ledger);
                }
                if (!r.usable()) {
                    // 鉴权 / 限流 / 网络 / 解析 —— 都要说清，并给替代路径。
                    // 静默返回空会让模型以为"网上没有这消息"，那是最危险的假阴性。
                    if (r.status() == EvidenceStatus.EMPTY) {
                        return ToolResult.ok("没有命中结果（provider=" + providerOf(r) + "）。"
                            + "可以换关键词、去掉 site 限定，或改用 web_fetch 直接抓已知 URL。");
                    }
                    return ToolResult.failed(r.note());
                }
                var sb = new StringBuilder();
                sb.append("来源：外部搜索（").append(providerOf(r)).append("），共 ")
                    .append(r.items().size()).append(" 条（引用时用 [E#]）；需要全文时用 web_fetch 抓 url。\n");
                for (var e : r.items()) {
                    sb.append('\n').append("[").append(label(e)).append("] ").append(e.title()).append('\n')
                      .append("   ").append(e.uri()).append('\n');
                    if (!e.text().isBlank()) sb.append("   ").append(e.text()).append('\n');
                }
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

    /** 财经新闻源的输出：明确标注"这是财经新闻，不是全网"。 */
    private static String formatNews(EvidenceResult r) {
        var sb = new StringBuilder();
        sb.append("【未配置搜索 API（WEBSEARCH_PROVIDER=none），改用财经新闻源】\n")
          .append("注意：这是财经新闻（东方财富/雅虎），不是全网检索；每条带日期与来源，引用时用 [E#]。\n");
        for (var e : r.items()) {
            sb.append('\n').append("[").append(label(e)).append("] ").append(e.title()).append('\n');
            if (e.uri() != null && !e.uri().isBlank()) sb.append("   ").append(e.uri()).append('\n');
            if (e.dated() != null) sb.append("   ").append(e.dated()).append('\n');
            if (!e.text().isBlank()) sb.append("   ").append(e.text()).append('\n');
        }
        return sb.toString().trim();
    }

    private static String providerOf(EvidenceResult r) {
        return r.items().isEmpty() ? "unknown"
            : (r.items().get(0).authority() == null ? "external" : r.items().get(0).authority());
    }

    // ── 内置 Bing 兜底（没有搜索 API 时）────────────────────

    /**
     * 没有外部搜索 provider 时，按内置站点配方抓一次搜索页。
     *
     * <p>必须**标注来源与局限**：这是搜索结果页的正文，夹着导航与广告；把它当成"结构化结果"
     * 会让模型把页脚链接当资料。返回里同时给出"想要干净结果该怎么配"。
     */
    ToolResult siteSearchFallback(String accountId, String term, EvidenceLedger ledger) {
        var bing = sites.find("bing").orElse(null);
        if (bing == null) {
            return ToolResult.failed("外部搜索未配置（WEBSEARCH_PROVIDER=none），且内置搜索站点不可用。"
                + "可改用 search_news（财经新闻源）或 web_fetch（已知 URL）。");
        }
        final String head = "【未配置搜索 API（WEBSEARCH_PROVIDER=none），改用内置 Bing 搜索页】";
        String url;
        try {
            url = bing.resolve(Map.of("q", term));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(head + "站点参数有误：" + e.getMessage());
        }
        var r = evidence.retrieve(SRC_FETCH, EvidenceQuery.structured(Map.of("url", url)), scope(), ledger);
        if (!r.usable()) {
            return switch (r.status()) {
                case EMPTY -> ToolResult.failed(
                    head + "正文为空（可能是脚本渲染或反爬页）。可改用 search_news（财经新闻源）。");
                case BLOCKED -> ToolResult.failed(head + "抓取被拒绝：" + r.note());
                default -> ToolResult.failed(head + "抓取失败（" + r.status() + "）：" + r.note()
                    + "。可改用 search_news（财经新闻源）。");
            };
        }
        var e = r.items().get(0);
        var ref = docs == null ? null
            : docs.materialize(accountId, DocumentStore.Kind.WEB, e.uri(), e.title(),
                e.text(), e.truncated(), null);
        var sb = new StringBuilder();
        sb.append(head).append('\n')
          .append("注意：这是搜索结果页的正文，含导航/广告噪声；引用前核对标题、来源与日期。")
          .append("要结构化结果请配置 WEBSEARCH_PROVIDER=deepseek|tavily|brave。\n");
        if (!e.title().isBlank()) sb.append("页面标题：").append(e.title()).append("\n");
        if (ref != null) {
            sb.append("来源：").append(ref.id()).append("（可用 doc_search 复核）\n")
              .append("字符数：").append(ref.chars());
            if (ref.truncated()) sb.append("（已截断）");
            sb.append("\n");
        }
        sb.append("\n").append(e.text());
        return ToolResult.ok(sb.toString());
    }

    // ── helpers ─────────────────────────────────────────────

    /** 有账本用账本编号；没有（节点/内部调用）就退回单条 [E1]，不假装有全局编号。 */
    private static String label(Evidence e) {
        return e.id() == null || e.id().isBlank() ? "E1" : e.id();
    }

    /** 工具调用没有 run 上下文：asOf 为空（实时）。回测路径走节点，不经过工具。 */
    private static EvidenceScope scope() {
        return EvidenceScope.live(null, "tool:web");
    }

    private static void putIfPresent(Map<String, String> map, String key, Object raw) {
        if (raw == null) return;
        String s = String.valueOf(raw).trim();
        if (!s.isEmpty()) map.put(key, s);
    }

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
