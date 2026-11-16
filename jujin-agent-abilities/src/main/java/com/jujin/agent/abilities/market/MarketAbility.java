package com.jujin.agent.abilities.market;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.account.WatchlistPort;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 轻工具集 —— 只依赖**已存在**的服务，零 LLM 成本（{@link com.jujin.agent.runtime.core.CostTier#FREE}）。
 *
 * <p><b>注意：这些不是从旧代码搬过来的，是新实现。</b>{@code ChatAgent} 里
 * {@code handleGetQuote} / {@code handleSearchNews} / {@code handleSearchStock} /
 * {@code handleManageWatchlist} 全是 TODO 桩（返回"功能即将推出"）——
 * 能力早就有（行情/新闻/索引/自选都实现了），但**聊天路径从来没接上**。
 *
 * <p>所以这批工具的价值不是"重构"，是**第一次把已有能力交到对话手里**。
 *
 * <p>装配方式：{@link #registryFor} 按账户 + 市场构造**请求级**注册表 ——
 * 工具闭包捕获当前账户（写自选、读持仓都只作用于该账户的数据分区）。
 */
public final class MarketAbility implements com.jujin.agent.runtime.tool.Ability {

    private final TencentQuoteClient quotes;
    private final NewsClient news;
    private final StockInfoIndex index;
    private final WatchlistPort watchlist;

    @Inject
    public MarketAbility(TencentQuoteClient quotes, NewsClient news,
                        StockInfoIndex index, WatchlistPort watchlist) {
        this.quotes = quotes;
        this.news = news;
        this.index = index;
        this.watchlist = watchlist;
    }

    /**
     * 按账户与市场构造请求级注册表。
     *
     * @param account 当前账户（决定自选读写的数据分区）
     * @param market  本次对话的市场（工具默认作用域）
     */
    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "market"; }
    @Override public String name() { return "行情与自选"; }
    @Override public String description() { return "查行情、搜新闻、检索股票、读写自选股"; }
    @Override public String whenToUse() { return "用户问价格/消息/找代码，或要改自选时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var a = accountOf(ctx);
        var m = marketOf(ctx);
        return java.util.List.of(getQuote(m), searchNews(m), searchStock(m),
            listWatchlist(a, m), addToWatchlist(a, m), removeFromWatchlist(a, m));
    }

    /** 从能力上下文还原账户对象（runtime 只给 id/名，业务对象留在本层构造）。 */
    private static AccountContext accountOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return new AccountContext(ctx.accountId(), ctx.accountName(), null,
            com.jujin.agent.storage.Market.valueOf(ctx.market()));
    }

    private static com.jujin.agent.storage.Market marketOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return com.jujin.agent.storage.Market.valueOf(ctx.market());
    }

public ToolRegistry registryFor(AccountContext account, com.jujin.agent.storage.Market market) {
        var m = market == null ? account.defaultMarket() : market;
        var reg = new ToolRegistry();
        reg.register(getQuote(m));
        reg.register(searchNews(m));
        reg.register(searchStock(m));
        reg.register(listWatchlist(account, m));
        reg.register(addToWatchlist(account, m));
        reg.register(removeFromWatchlist(account, m));
        return reg;
    }

    // ── 行情 ────────────────────────────────────────────────

    Tool getQuote(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "get_quote"; }
            @Override public String description() {
                return "查询单只股票的最新行情（现价/涨跌幅/成交额/PE/PB）。用户问「现在多少钱」「涨了没」「估值多少」时用。";
            }
            @Override public String whenToUse() { return "查现价、涨跌幅、估值倍数时先走它；任何需要「当前价格」的判断都以它为准"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of("code", Map.of("type", "string",
                    "description", "股票代码，如 600519 / AAPL / 00700")), List.of("code"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                String code = String.valueOf(args.get("code")).trim();
                var q = quotes.fetchOne(StockIdentity.of(code, market));
                if (q == null) {
                    return ToolResult.failed("未取到 " + code + " 的行情（代码可能不存在或行情源暂不可用）");
                }
                var sb = new StringBuilder();
                sb.append(q.name() == null ? code : q.name()).append("（").append(q.code()).append("）\n");
                sb.append("现价：").append(q.curPrice()).append("\n");
                if (q.changePctComputed() != null) sb.append("涨跌幅：").append(q.changePctComputed()).append("%\n");
                if (q.open() != null) sb.append("今开：").append(q.open()).append("  昨收：").append(q.lastClose()).append("\n");
                if (q.high() != null) sb.append("最高：").append(q.high()).append("  最低：").append(q.low()).append("\n");
                if (q.amount() != null) sb.append("成交额：").append(q.amount()).append("\n");
                if (q.pe() != null) sb.append("PE：").append(q.pe()).append("  ");
                if (q.pb() != null) sb.append("PB：").append(q.pb());
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

    // ── 新闻 ────────────────────────────────────────────────

    Tool searchNews(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "search_news"; }
            @Override public String description() {
                return "按关键词搜索财经新闻/公告（支持时间范围）。用户问「有什么消息」「最近出什么事了」时用。";
            }
            @Override public String whenToUse() { return "用户问「最近有什么消息/出什么事了」，或需要解释异动的原因"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.NEWS;
            }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "query", Map.of("type", "string", "description", "关键词，如 茅台 或 减持"),
                    "days", Map.of("type", "integer", "description", "最近多少天（可选，默认 30）")),
                    List.of("query"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String q = String.valueOf(args.get("query")).trim();
                int days = args.get("days") instanceof Number n ? n.intValue() : 30;
                var from = java.time.LocalDate.now().minusDays(Math.max(days, 1));
                var articles = news.search(q, market, from, java.time.LocalDate.now());
                if (articles == null || articles.isEmpty()) return "近 " + days + " 天没有找到与「" + q + "」相关的新闻";
                return NewsClient.formatArticles(articles);
            }
        };
    }

    // ── 股票检索 ─────────────────────────────────────────────

    Tool searchStock(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "search_stock"; }
            @Override public String description() {
                return "按名称/拼音/代码片段检索股票，返回候选清单（代码 + 名称）。用户说的是公司名而不是代码时，先用它定位代码。";
            }
            @Override public String whenToUse() { return "用户给的是公司名/拼音而不是代码时必须先定位代码"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of("query", Map.of("type", "string",
                    "description", "公司名、拼音首字母或代码片段，如 茅台 / gzmt / 6005")),
                    List.of("query"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String q = String.valueOf(args.get("query")).trim();
                List<StockIdentity> hits = index.search(q, 10);
                if (hits == null || hits.isEmpty()) return "没有匹配「" + q + "」的股票";
                var sb = new StringBuilder("匹配结果：\n");
                for (var h : hits) {
                    sb.append("- ").append(h.code()).append("  ").append(h.name())
                        .append("（").append(h.market()).append("）\n");
                }
                return sb.toString().trim();
            }
        };
    }

    // ── 自选（写操作，作用于当前账户分区）────────────────────

    Tool listWatchlist(AccountContext account, com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "list_watchlist"; }
            @Override public String description() {
                return "列出当前账户的自选股。用户问「我的自选」「我关注了哪些」时用。";
            }
            @Override public String whenToUse() { return "用户问「我的自选有哪些」，也是改动自选前的确认步骤"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() { return schema(Map.of(), List.of()); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                Set<String> codes = watchlist.load(account.accountId(), market);
                if (codes == null || codes.isEmpty()) return "当前账户（" + account.accountName() + "）的自选是空的";
                return "当前账户（" + account.accountName() + "）自选 " + codes.size() + " 只：\n"
                    + String.join("、", codes);
            }
        };
    }

    Tool addToWatchlist(AccountContext account, com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "add_to_watchlist"; }
            @Override public String description() {
                return "把股票加入当前账户的自选。用户说「加自选」「关注一下」时用。";
            }
            @Override public String whenToUse() { return "用户明确说「加入自选/关注一下」"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of("codes", Map.of("type", "string",
                    "description", "一个或多个股票代码，逗号分隔")), List.of("codes"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                var parsed = parseCodes(args.get("codes"));
                var valid = new LinkedHashSet<String>();
                var invalid = new LinkedHashSet<String>();
                for (String c : parsed) {
                    if (validCode(c, market)) valid.add(c); else invalid.add(c);
                }
                if (valid.isEmpty()) {
                    return ToolResult.failed("没有可加入的代码"
                        + (invalid.isEmpty() ? "" : "（无效代码：" + String.join("、", invalid) + "）"));
                }
                var before = new LinkedHashSet<>(watchlist.load(account.accountId(), market));
                var added = new LinkedHashSet<>(valid);
                added.removeAll(before);
                var present = new LinkedHashSet<>(valid);
                present.retainAll(before);
                var after = watchlist.update(account.accountId(), market, cur -> {
                    cur.addAll(valid);
                    return cur;
                });
                var sb = new StringBuilder();
                if (!added.isEmpty()) sb.append("已加入 ").append(String.join("、", added));
                if (!present.isEmpty()) {
                    if (sb.length() > 0) sb.append("；");
                    sb.append("已在自选 ").append(String.join("、", present));
                }
                if (!invalid.isEmpty()) {
                    if (sb.length() > 0) sb.append("；");
                    sb.append("无效代码 ").append(String.join("、", invalid));
                }
                sb.append("；当前共 ").append(after.size()).append(" 只");
                return ToolResult.counts(sb.toString(), valid.size(), invalid.size());
            }
        };
    }

    Tool removeFromWatchlist(AccountContext account, com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "remove_from_watchlist"; }
            @Override public String description() {
                return "把股票从当前账户的自选移除。用户说「删掉」「取消关注」时用。";
            }
            @Override public String whenToUse() { return "用户明确说「删掉/取消关注」"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of("codes", Map.of("type", "string",
                    "description", "一个或多个股票代码，逗号分隔")), List.of("codes"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                var parsed = parseCodes(args.get("codes"));
                var valid = new LinkedHashSet<String>();
                var invalid = new LinkedHashSet<String>();
                for (String c : parsed) {
                    if (validCode(c, market)) valid.add(c); else invalid.add(c);
                }
                if (valid.isEmpty()) {
                    return ToolResult.failed("没有可移除的代码"
                        + (invalid.isEmpty() ? "" : "（无效代码：" + String.join("、", invalid) + "）"));
                }
                var before = new LinkedHashSet<>(watchlist.load(account.accountId(), market));
                var removed = new LinkedHashSet<>(valid);
                removed.retainAll(before);
                var absent = new LinkedHashSet<>(valid);
                absent.removeAll(before);
                var after = watchlist.update(account.accountId(), market, cur -> {
                    cur.removeAll(valid);
                    return cur;
                });
                var sb = new StringBuilder();
                if (!removed.isEmpty()) sb.append("已移除 ").append(String.join("、", removed));
                if (!absent.isEmpty()) {
                    if (sb.length() > 0) sb.append("；");
                    sb.append("未在自选 ").append(String.join("、", absent));
                }
                if (!invalid.isEmpty()) {
                    if (sb.length() > 0) sb.append("；");
                    sb.append("无效代码 ").append(String.join("、", invalid));
                }
                sb.append("；当前共 ").append(after.size()).append(" 只");
                // 未在自选 = 目标状态已成立（no-op），不算 failure；无效代码才算
                return ToolResult.counts(sb.toString(), removed.size(), invalid.size());
            }
        };
    }

    // ── helpers ─────────────────────────────────────────────

    private static Set<String> parseCodes(Object raw) {
        var out = new LinkedHashSet<String>();
        if (raw == null) return out;
        for (String part : String.valueOf(raw).split("[,，、\\s]+")) {
            String c = part.trim();
            if (!c.isEmpty()) out.add(c);
        }
        return out;
    }

    /** CN 自选只接受 6 位代码；其它市场保持宽松（代码格式不是这一层能定的）。 */
    private static boolean validCode(String code, Market market) {
        return market != Market.CN || code.matches("\\d{6}");
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }
}
