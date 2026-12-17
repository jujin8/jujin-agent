package com.jujin.agent.abilities.market;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
 * <p>装配方式：{@link #toolsFor} 按账户 + 市场构造**请求级**注册表 ——
 * 工具闭包捕获当前账户（写自选、读持仓都只作用于该账户的数据分区）。
 */
public final class MarketAbility implements com.jujin.agent.runtime.tool.Ability {

    private final LatestQuotePort quotes;
    private final NewsClient news;
    private final StockCatalogPort index;
    private final WatchlistPort watchlist;
    /** 历史 K 线（前复权/原始）—— 缺省可为 null（老测试/裁剪场景）。 */
    private final KlineReadPort klines;
    private final FundamentalPort fundamentals;
    private final AlertService alerts;

    /**
     * 最新一根日 K 用实时快照覆盖时使用的 bar。
     *
     * <p>本地日线源可能在收盘后仍停留在较早的快照；`get_quotes` 的
     * Tencent 快照是同一交易日的最终价。只覆盖“今天”的最后一根，
     * 并在输出里保留原 K 线值，历史序列不回溯改写。
     */
    private record QuoteBar(LocalDate date, BigDecimal open, BigDecimal high,
                            BigDecimal low, BigDecimal close, long volume,
                            BigDecimal amount) implements KLineBar {}

    private record BarOverlay(KLineBar bar, BigDecimal originalClose,
                              BigDecimal originalAmount, com.jujin.agent.market.model.GlobalQuote quote) {}

    private record QuoteCheck(BarOverlay overlay,
                              com.jujin.agent.market.model.GlobalQuote quote,
                              boolean previousCloseOnly) {}

    private record Drawdown(KLineBar peak, KLineBar trough, double pct) {}

    private static final DateTimeFormatter QUOTE_TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    @Inject
    public MarketAbility(LatestQuotePort quotes, NewsClient news, StockCatalogPort index,
                         WatchlistPort watchlist, KlineReadPort klines,
                         FundamentalPort fundamentals, AlertService alerts) {
        this.quotes = quotes;
        this.news = news;
        this.index = index;
        this.watchlist = watchlist;
        this.klines = klines;
        this.fundamentals = fundamentals;
        this.alerts = alerts;
    }

    public MarketAbility(LatestQuotePort quotes, NewsClient news,
                         StockCatalogPort index, WatchlistPort watchlist) {
        this(quotes, news, index, watchlist, null, null, null);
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
        var a = com.jujin.agent.abilities.support.AbilityContexts.accountOf(ctx);
        var m = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return java.util.List.of(getQuotes(a, m), searchNews(m), searchStock(m),
            listWatchlist(a, m), addToWatchlist(a, m), removeFromWatchlist(a, m),
            priceHistory(m), fundamentalsTool(), listAlerts(a), createAlert(a, m), cancelAlert(a),
            marketOverview(), marketStatus(m));
    }

    // ── 行情 ────────────────────────────────────────────────

    Tool getQuotes(AccountContext account, com.jujin.agent.storage.Market market) {
        return getQuotes(account, market, this::fetchQuotes);
    }

    Tool getQuotes(AccountContext account, com.jujin.agent.storage.Market market, BatchQuotes batch) {
        return new Tool() {
            @Override public String name() { return "get_quotes"; }
            @Override public String description() {
                return "查询股票最新行情（现价/涨跌幅/成交额/PE(TTM)/PB/总市值）："
                    + "\n- 传 `code` 或只传一个代码：返回单只详情；"
                    + "\n- 传 `codes`：批量报价（最多 50 个，超出截断）；"
                    + "\n- 都不传：默认查当前账户、当前市场的自选。"
                    + "\n\n缺失报价会逐只列出（不用 0 代替）；整批取不到/限流/网络异常返回失败。"
                    + "\n\n**PE/市值口径**：PE(TTM) 用当前价/TTM EPS 计算；PB 和总市值是同一快照。"
                    + "历史分位、行业中位数和估值日数据用 get_valuation，不要把估值日数字当实时值。"
                    + "若要给止损价/前低，另调 get_price_history；本工具不提供历史低点。";
            }
            @Override public String whenToUse() {
                return "用户问「现在多少钱/涨了没」「我的自选今天怎么样」「这几只现在什么价」时；"
                    + "单只/自选的当前快照以它为准。指数大盘用 get_market_overview，"
                    + "完整收盘简报用 get_daily_briefing，历史序列用 get_price_history。";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string",
                        "description", "单只股票代码（可选，如 600519 / AAPL / 00700）"),
                    "codes", Map.of("type", "array", "items", Map.of("type", "string"),
                        "description", "批量代码（可选，最多 50；不传且不传 code 时用当前账户自选）"),
                    "scope", Map.of("type", "string", "enum", List.of("watchlist"),
                        "description", "可选：watchlist = 当前账户自选（默认）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                String single = text(args.get("code"));
                Object rawCodes = args.get("codes");
                if (single != null && (rawCodes == null
                        || (rawCodes instanceof List<?> l && l.isEmpty()))) {
                    var index = indexAlias(single);
                    if (index != null) return renderIndexQuote(index);
                    return renderSingleQuote(market, single);
                }
                return renderWatchlistQuotes(account, market, batch, args);
            }
        };
    }

    private ToolResult renderSingleQuote(com.jujin.agent.storage.Market market, String code) throws Exception {
        var q = quotes.latest(StockIdentity.of(code, market));
        if (q == null) {
            return ToolResult.failed("未取到 " + code + " 的行情（代码可能不存在或行情源暂不可用）");
        }
        var sb = new StringBuilder();
        sb.append(q.name() == null ? code : q.name()).append("（").append(q.code()).append("）\n");
        appendQuoteTime(sb, q, market);
        sb.append("现价：").append(q.curPrice()).append("\n");
        if (q.changePctComputed() != null) sb.append("涨跌幅：").append(q.changePctComputed()).append("%\n");
        if (q.open() != null) sb.append("今开：").append(q.open()).append("  昨收：").append(q.lastClose()).append("\n");
        if (q.high() != null) sb.append("最高：").append(q.high()).append("  最低：").append(q.low()).append("\n");
        if (q.amount() != null) sb.append("成交额：").append(q.amount()).append(" 万元\n");
        // PE(静) 是行情源字段；get_quotes 的估值口径优先用按 TTM EPS 计算的 peTtm。
        if (q.peTtm() != null) {
            sb.append("PE(TTM)：").append(num(q.peTtm()));
            if (q.pe() != null && q.pe().compareTo(q.peTtm()) != 0) {
                sb.append("  静态PE：").append(num(q.pe()));
            }
        } else if (q.pe() != null) {
            sb.append("静态PE：").append(num(q.pe()));
        }
        if (q.pb() != null) sb.append("  PB：").append(num(q.pb()));
        if (q.peTtm() != null && q.curPrice() != null && q.peTtm().signum() != 0) {
            sb.append("\nTTM EPS：").append(num(q.curPrice().divide(q.peTtm(), 2,
                java.math.RoundingMode.HALF_UP)));
        }
        if (q.totalValue() != null) {
            sb.append("\n总市值：").append(num(q.totalValue())).append(" 亿");
        } else if (q.marketCap() != null) {
            sb.append("\n总市值：").append(num(q.marketCap())).append(" 亿");
        }
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 新闻 ────────────────────────────────────────────────

    Tool searchNews(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "search_news"; }
            @Override public String description() {
                return "按关键词搜索财经新闻/公告（支持时间范围）。用户问「有什么消息」「最近出什么事了」时用。"
                    + "\n\n**与 stock_event_research 的区别**：本工具按关键词跨股票搜索；"
                    + "要看单只股票的公告+新闻时间线或事件后收益，用 stock_event_research。";
            }
            @Override public String whenToUse() {
                return "用户问跨股票的关键词财经新闻/公告（「最近有什么消息/出什么事了」）时；"
                    + "单票公告+新闻时间线或事件后表现用 stock_event_research，"
                    + "外部网页/政策用 web_search。";
            }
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
                var today = marketToday(market);
                var from = today.minusDays(Math.max(days, 1));
                var articles = news.search(q, market, from, today);
                if (articles == null || articles.isEmpty()) return "近 " + days + " 天没有找到与「" + q + "」相关的新闻";
                return NewsClient.formatArticles(articles);
            }
        };
    }

    // ── 历史 K 线 ───────────────────────────────────────────

    Tool priceHistory(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "get_price_history"; }
            @Override public String description() {
                return "查询单只股票的历史 K 线（日/周/月）。默认前复权（qfq），可选原始价（raw）；"
                    + "输出日期/OHLC/成交量(手)/成交额(万元)，并给出数据最新日期、"
                    + "近 5/20/60 交易日收益、区间最高价/最高收盘、盘中/收盘最大回撤和当前回撤。"
                    + "最新一根日线若与同日 get_quotes 快照冲突，会明确标注并以快照覆盖展示。只读。";
            }
            @Override public String whenToUse() {
                return "用户问单只股票/ETF 的「最近走势/历史价格/某段时间涨跌」或需要历史序列时；"
                    + "指数/大盘走势用 get_market_overview，实时现价用 get_quotes。";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "股票代码，如 600519 / AAPL / 00700"),
                    "from", Map.of("type", "string", "description", "起始日期 YYYY-MM-DD（可选，默认 to−2 年）"),
                    "to", Map.of("type", "string", "description", "截止日期 YYYY-MM-DD（可选，默认今天）"),
                    "period", Map.of("type", "string", "enum", List.of("DAILY", "WEEKLY", "MONTHLY"),
                        "description", "周期（可选，默认 DAILY）"),
                    "adjust", Map.of("type", "string", "enum", List.of("qfq", "raw"),
                        "description", "复权方式（可选，默认 qfq 前复权；raw=原始价）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回最近 N 根（默认 120，最大 500）")),
                    "required", List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderPriceHistory(args);
            }
        };
    }

    private ToolResult renderPriceHistory(Map<String, Object> args) {
        if (klines == null) return ToolResult.failed("K 线读取端口未注入（裁剪/测试场景）。");
        String code = text(args.get("code"));
        if (code == null) return ToolResult.failed("缺少 code。");
        var m = com.jujin.agent.storage.Market.detect(code);
        String invalid = invalidCode(code, m);
        if (invalid != null) return ToolResult.failed(invalid);
        var index = indexAlias(code);

        KlinePeriod period = KlinePeriod.DAILY;
        String p = text(args.get("period"));
        if (p != null) {
            String raw = p.toUpperCase(Locale.ROOT);
            if (raw.length() == 2 && raw.charAt(0) == '1') raw = raw.substring(1);
            period = switch (raw) {
                case "DAILY" -> KlinePeriod.DAILY;
                case "WEEKLY" -> KlinePeriod.WEEKLY;
                case "MONTHLY" -> KlinePeriod.MONTHLY;
                case "D", "W", "M" -> KlinePeriod.ofCode(raw);
                default -> null;
            };
            if (period == null) return ToolResult.failed("period 必须是 DAILY/WEEKLY/MONTHLY。");
        }
        String adj = text(args.get("adjust"));
        boolean qfq = adj == null || adj.equalsIgnoreCase("qfq");
        if (adj != null && !qfq && !adj.equalsIgnoreCase("raw")) {
            return ToolResult.failed("adjust 只支持 qfq（前复权）或 raw（原始价）。");
        }
        int limit = args.get("limit") instanceof Number n ? n.intValue() : 120;
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        boolean clampedLimit = limit > 500;
        if (clampedLimit) limit = 500;

        String queryCode = index == null ? code : index.localCode();
        var queryMarket = index == null ? m : com.jujin.agent.storage.Market.CN;
        // “今天”按标的所属市场时区计算：UTC runner 上上海可能已经是次日。
        var today = marketToday(queryMarket);
        LocalDate to;
        LocalDate from;
        try {
            to = text(args.get("to")) == null ? today : LocalDate.parse(text(args.get("to")));
            from = text(args.get("from")) == null ? to.minusYears(2) : LocalDate.parse(text(args.get("from")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("from/to 必须是 YYYY-MM-DD。");
        }
        String note = "";
        if (to.isAfter(today)) {
            to = today;
            note = "（to 晚于今天，已按今天处理）";
        }
        if (from.isAfter(to)) return ToolResult.failed("from 不能晚于 to。");
        List<com.jujin.agent.storage.KLineBar> bars;
        try {
            bars = index != null ? klines.queryIndex(queryCode, queryMarket, period, from, to)
                : qfq ? klines.query(queryCode, queryMarket, period, from, to)
                : klines.queryRaw(queryCode, queryMarket, period, from, to);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取 K 线失败：" + e.getMessage());
        }
        if (bars == null || bars.isEmpty()) {
            LocalDate latest = index == null
                ? klines.latestDate(queryCode, queryMarket, period).orElse(null) : null;
            return ToolResult.ok(displayCode(index, code)
                + " 在 " + from + ".." + to + " 没有 K 线（可能停牌/未上市/区间无交易日）"
                + (latest != null ? "；该标的现有数据最新到 " + latest : "") + note);
        }
        var allBars = new ArrayList<>(bars);
        allBars.sort(java.util.Comparator.comparing(com.jujin.agent.storage.KLineBar::date));
        QuoteCheck check = index == null && period == KlinePeriod.DAILY
            ? latestQuoteCheck(queryCode, queryMarket, allBars) : null;
        BarOverlay overlay = check == null ? null : check.overlay();
        if (overlay != null) allBars.set(allBars.size() - 1, overlay.bar());
        var statsBars = List.copyOf(allBars);

        LocalDate latest = index == null
            ? klines.latestDate(queryCode, queryMarket, period).orElse(null)
            : allBars.get(allBars.size() - 1).date();
        int total = allBars.size();
        boolean truncated = total > limit;
        var sorted = truncated
            ? new ArrayList<>(allBars.subList(total - limit, total)) : allBars;

        var sb = new StringBuilder();
        sb.append(displayCode(index, code)).append("（").append(queryMarket).append("）")
            .append(period.name())
            .append(index != null ? " 指数（不复权）" : qfq ? " 前复权" : " 原始价")
            .append("：").append(from).append("..").append(to)
            .append("，共 ").append(total).append(" 根")
            .append(truncated ? "；仅显示最近 " + limit + " 根" : "")
            .append(clampedLimit ? "（limit 超过 500 已截断）" : "")
            .append(note).append("\n");
        if (latest != null) sb.append("数据最新日期：").append(latest).append("\n");
        if (overlay != null) {
            var q = overlay.quote();
            sb.append("⚠️ 最新日K与实时快照不一致：K线源 ")
                .append(overlay.bar().date()).append(" 收").append(num(overlay.originalClose()))
                .append("、").append(wanYi(overlay.originalAmount()))
                .append("；实时快照 ").append(num(q.curPrice()))
                .append("、").append(wanYi(q.amount()))
                .append("。已用实时快照覆盖最新一根，K线历史保留原值。\n");
        } else if (check != null && check.previousCloseOnly() && check.quote() != null
            && check.quote().lastClose() != null
            && statsBars.get(statsBars.size() - 1).close() != null
            && check.quote().lastClose().compareTo(
                statsBars.get(statsBars.size() - 1).close()) != 0) {
            var last = statsBars.get(statsBars.size() - 1);
            sb.append("⚠️ 上一交易日日线收盘 ").append(num(last.close()))
                .append("（").append(last.date()).append("）与行情快照昨收 ")
                .append(num(check.quote().lastClose()))
                .append(" 不一致；历史统计按日线，当前价以 get_quotes 为准。\n");
        }
        appendHistoryStats(sb, statsBars);
        sb.append("日期        开      高      低      收      成交量(手)    成交额(万元)\n");
        var fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd");
        for (var b : sorted) {
            sb.append(b.date().format(fmt)).append("  ")
                .append(num(b.open())).append("  ").append(num(b.high())).append("  ")
                .append(num(b.low())).append("  ").append(num(b.close())).append("  ")
                .append(b.volume()).append("  ")
                .append(index == null ? num(b.amount()) : "-").append('\n');
        }
        if (index != null) {
            sb.append("说明：指数 K 线源不提供真实成交额，成交额列以 - 表示；")
                .append("当日成交额见 get_daily_briefing / 行情快照。");
        }
        return ToolResult.ok(sb.toString().trim());
    }

    private static String displayCode(IndexAlias index, String raw) {
        return index == null ? raw : index.name() + "（" + index.localCode() + "）";
    }

    private static String num(java.math.BigDecimal v) {
        return v == null ? "-" : v.stripTrailingZeros().toPlainString();
    }

    private static String price2(java.math.BigDecimal v) {
        return v == null ? "-" : String.format(Locale.ROOT, "%.2f", v.doubleValue());
    }

    /** 统一行情快照时间（Asia/Shanghai），避免把估值日/日线日混成当前。 */
    private static void appendQuoteTime(StringBuilder sb,
                                        com.jujin.agent.market.model.GlobalQuote q,
                                        Market market) {
        if (q == null || q.timestamp() == null) return;
        ZoneId zone = marketZone(market);
        sb.append("数据时间：")
            .append(QUOTE_TIME.format(q.timestamp().atZone(zone)))
            .append("（").append(zone.getId()).append("）\n");
    }

    /** 行情快照日期必须按标的交易所时区解释，不能把美股/港股时间强行折算成上海日期。 */
    private static ZoneId marketZone(Market market) {
        return switch (market == null ? Market.CN : market) {
            case CN -> ZoneId.of("Asia/Shanghai");
            case HK -> ZoneId.of("Asia/Hong_Kong");
            case US -> ZoneId.of("America/New_York");
        };
    }

    /** “今天”按市场时区取日期，不能用服务器默认时区（UTC 上上海可能已跨日）。 */
    private static LocalDate marketToday(Market market) {
        return LocalDate.now(marketZone(market));
    }

    /** 成交额（万元）转亿元，供日线/快照对照；缺失返回 —。 */
    private static String wanYi(java.math.BigDecimal wan) {
        return wan == null ? "—"
            : String.format(Locale.ROOT, "%.2f亿", wan.doubleValue() / 10_000);
    }

    /**
     * 最后一根日线与同日实时快照不一致时，用快照覆盖展示。
     *
     * <p>日线源在收盘后可能仍停留在较早的盘面，而同一天的 get_quotes
     * 已经是最终快照。仅覆盖“今天”的最新一根；历史值不重写。取不到
     * 快照、日期不同或数值一致时保持原 K 线。若快照已是次日（只有昨收），
     * 返回 quote 供“上一交易日收盘对不上”的提示使用。
     */
    private QuoteCheck latestQuoteCheck(String code,
                                        com.jujin.agent.storage.Market market,
                                        List<KLineBar> bars) {
        if (quotes == null || bars == null || bars.isEmpty()) return null;
        var last = bars.get(bars.size() - 1);
        // 只对最近几天的日线查询快照，避免历史查询无条件联网。
        ZoneId zone = marketZone(market);
        LocalDate marketToday = LocalDate.now(zone);
        if (last.date().isBefore(marketToday.minusDays(4))) return null;
        try {
            var q = quotes.latest(StockIdentity.of(code, market));
            if (q == null) return null;
            if (q.curPrice() == null && q.open() == null && q.high() == null
                    && q.low() == null && q.volume() == 0 && q.amount() == null) return null;
            LocalDate quoteDate = q.timestamp() == null
                ? marketToday
                : q.timestamp().atZone(zone).toLocalDate();
            if (quoteDate.isBefore(last.date())) return null;
            if (!quoteDate.equals(last.date())) {
                // Only compare yesterday's close with today's lastClose. A recent but older
                // historical query (e.g. ending three days ago) must not be labelled as a
                // stale daily-bar mismatch against today's quote snapshot.
                if (last.date().equals(quoteDate.minusDays(1))) {
                    return new QuoteCheck(null, q, true);
                }
                return null;
            }
            boolean closeDiff = q.curPrice() != null && (last.close() == null
                || q.curPrice().compareTo(last.close()) != 0);
            boolean amountDiff = q.amount() != null && (last.amount() == null
                || q.amount().compareTo(last.amount()) != 0);
            if (!closeDiff && !amountDiff) return new QuoteCheck(null, q, false);
            var bar = new QuoteBar(last.date(),
                q.open() != null ? q.open() : last.open(),
                q.high() != null ? q.high() : last.high(),
                q.low() != null ? q.low() : last.low(),
                q.curPrice() != null ? q.curPrice() : last.close(),
                q.volume() > 0 ? q.volume() : last.volume(),
                q.amount() != null ? q.amount() : last.amount());
            return new QuoteCheck(new BarOverlay(bar, last.close(), last.amount(), q), q, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 历史区间统计：精确交易日窗口 + 最高价/最高收盘，避免模型用错口径。 */
    private static void appendHistoryStats(StringBuilder sb, List<KLineBar> bars) {
        if (bars == null || bars.isEmpty()) return;
        var last = bars.get(bars.size() - 1);
        if (last.close() == null) return;
        sb.append("统计（收盘价口径，截至 ").append(last.date()).append("）：\n  ");
        int printed = 0;
        for (int n : new int[]{5, 20, 60}) {
            if (bars.size() <= n) continue;
            var base = bars.get(bars.size() - 1 - n);
            if (base.close() == null || base.close().signum() == 0) continue;
            double ret = last.close().divide(base.close(), 8, java.math.RoundingMode.HALF_UP)
                .doubleValue() - 1;
            if (printed++ > 0) sb.append("｜");
            sb.append("近").append(n).append("交易日 ")
                .append(String.format(Locale.ROOT, "%+.1f%%", ret * 100))
                .append("（").append(base.date()).append(" 收")
                .append(num(base.close())).append("→").append(num(last.close())).append("）");
        }
        if (printed > 0) sb.append('\n');
        KLineBar high = null, low = null, highClose = null;
        for (var b : bars) {
            if (b.high() != null && (high == null || b.high().compareTo(high.high()) > 0)) high = b;
            if (b.low() != null && (low == null || b.low().compareTo(low.low()) < 0)) low = b;
            if (b.close() != null
                && (highClose == null || b.close().compareTo(highClose.close()) > 0)) {
                highClose = b;
            }
        }
        if (high != null) {
            sb.append("  区间最高价 ").append(price2(high.high()))
                .append("（").append(high.date()).append("）");
        }
        if (highClose != null) {
            if (high != null) sb.append("｜");
            sb.append("最高收盘 ").append(price2(highClose.close()))
                .append("（").append(highClose.date()).append("）");
        }
        if (low != null) {
            sb.append("｜区间最低价 ").append(price2(low.low()))
                .append("（").append(low.date()).append("）");
        }
        sb.append('\n');

        Drawdown intraday = maxDrawdown(bars, true);
        Drawdown close = maxDrawdown(bars, false);
        if (intraday != null || close != null) {
            sb.append("  最大回撤：");
            if (intraday != null) {
                sb.append("盘中 ").append(pctSigned(intraday.pct()))
                    .append("（").append(price2(intraday.peak().high()))
                    .append("@").append(intraday.peak().date()).append("→")
                    .append(price2(intraday.trough().low())).append("@")
                    .append(intraday.trough().date()).append("）");
            }
            if (close != null) {
                if (intraday != null) sb.append("｜");
                sb.append("收盘 ").append(pctSigned(close.pct()))
                    .append("（").append(price2(close.peak().close()))
                    .append("@").append(close.peak().date()).append("→")
                    .append(price2(close.trough().close())).append("@")
                    .append(close.trough().date()).append("）");
            }
            sb.append('\n');
        }
        if (last.close() != null) {
            sb.append("  当前收盘 ").append(num(last.close()))
                .append("（").append(last.date()).append("）");
            if (high != null && high.high() != null && high.high().signum() != 0) {
                sb.append("｜较区间最高价 ")
                    .append(pctSigned(last.close().doubleValue()
                        / high.high().doubleValue() - 1));
            }
            if (highClose != null && highClose.close() != null
                && highClose.close().signum() != 0) {
                sb.append("｜较最高收盘 ")
                    .append(pctSigned(last.close().doubleValue()
                        / highClose.close().doubleValue() - 1));
            }
            sb.append('\n');
        }
    }

    private static Drawdown maxDrawdown(List<KLineBar> bars, boolean intraday) {
        KLineBar peak = null;
        Drawdown worst = null;
        for (var b : bars) {
            if (intraday) {
                // Daily/weekly/monthly OHLC has no intraperiod ordering. Never assume
                // this bar's high happened before its low; only compare a prior-period
                // peak with a later-period low, then promote this bar's high.
                if (peak != null && peak.date().isBefore(b.date())
                    && peak.high() != null && peak.high().signum() != 0
                    && b.low() != null) {
                    double dd = b.low().doubleValue() / peak.high().doubleValue() - 1;
                    if (worst == null || dd < worst.pct()) {
                        worst = new Drawdown(peak, b, dd);
                    }
                }
                if (b.high() != null && (peak == null
                    || b.high().compareTo(peak.high()) > 0)) {
                    peak = b;
                }
            } else {
                if (b.close() != null && (peak == null
                    || b.close().compareTo(peak.close()) > 0)) {
                    peak = b;
                }
                if (peak != null && peak.close() != null && peak.close().signum() != 0
                    && b.close() != null) {
                    double dd = b.close().doubleValue() / peak.close().doubleValue() - 1;
                    if (worst == null || dd < worst.pct()) {
                        worst = new Drawdown(peak, b, dd);
                    }
                }
            }
        }
        return worst;
    }

    private static String pctSigned(double v) {
        return String.format(Locale.ROOT, "%+.1f%%", v * 100);
    }

    // ── 财报 ────────────────────────────────────────────────

    Tool fundamentalsTool() {
        return new Tool() {
            @Override public String name() { return "get_fundamentals"; }
            @Override public String description() {
                return "查询单只股票最近几期财报（营收/净利/ROE/EPS/BPS/毛利率/净利率/负债率/流动比率/同比等）。"
                    + "按披露滞后取数（避免前视）；源对空值以 0 填充，0 可能代表未披露。只读。";
            }
            @Override public String whenToUse() {
                return "用户问「业绩怎么样/财报如何/估值基础」时；估值倍数用 get_quotes";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.WEEKLY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "股票代码"),
                    "quarters", Map.of("type", "integer",
                        "description", "最近几期（默认 8，最大 16）"),
                    "date", Map.of("type", "string",
                        "description", "截至日期 YYYY-MM-DD（可选，默认今天；按披露滞后取数）")),
                    "required", List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderFundamentals(args);
            }
        };
    }

    private ToolResult renderFundamentals(Map<String, Object> args) {
        if (fundamentals == null) return ToolResult.failed("财报端口未注入（裁剪/测试场景）。");
        String code = text(args.get("code"));
        if (code == null) return ToolResult.failed("缺少 code。");
        var m = com.jujin.agent.storage.Market.detect(code);
        String invalid = invalidCode(code, m);
        if (invalid != null) return ToolResult.failed(invalid);
        if (indexAlias(code) != null) {
            return ToolResult.failed("指数没有财报数据；指数行情用 get_quotes / get_market_overview。");
        }
        int quarters = args.get("quarters") instanceof Number n ? n.intValue() : 8;
        if (quarters < 1) return ToolResult.failed("quarters 必须 >= 1。");
        boolean clamped = quarters > 16;
        if (clamped) quarters = 16;
        var today = marketToday(m);
        LocalDate asOf;
        try {
            String raw = text(args.get("date"));
            if (raw == null) raw = text(args.get("as_of"));
            asOf = raw == null ? today : LocalDate.parse(raw);
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("date 必须是 YYYY-MM-DD。");
        }
        String note = "";
        if (asOf.isAfter(today)) {
            asOf = today;
            note = "（as_of 晚于今天，已按今天处理）";
        }
        List<String> lines;
        try {
            lines = fundamentals.queryHistory(code, asOf, 90, quarters);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取财报失败：" + e.getMessage());
        }
        if (lines == null || lines.isEmpty()) {
            return ToolResult.ok(code + " 截至 " + asOf + " 没有可用财报（可能未披露或不在覆盖范围）" + note);
        }
        var sb = new StringBuilder(code).append(" 最近 ").append(lines.size()).append(" 期财报")
            .append(clamped ? "（quarters 超过 16 已截断）" : "").append(note).append("\n");
        var parsedRows = new ArrayList<JsonObject>();
        for (String line : lines) {
            JsonObject o;
            try {
                o = JsonUtils.parseObject(line);
            } catch (RuntimeException e) {
                continue;
            }
            if (o == null) continue;
            parsedRows.add(o);
            String reportDate = o.getString("reportDate");
            String announce = o.getString("announceDate");
            sb.append("\n【").append(reportDate == null ? "未知" : reportDate)
                .append("｜").append(periodType(reportDate)).append("】")
                .append(" 披露：").append(announce == null || announce.isBlank() ? "未知" : announce).append("\n");
            sb.append("营收：").append(field(o, "revenue")).append("　净利润：").append(field(o, "netProfit"))
                .append("　ROE：").append(field(o, "roe")).append("%　EPS：").append(field(o, "eps"))
                .append("　BPS：").append(field(o, "bps")).append("\n");
            sb.append("毛利率：").append(field(o, "grossMargin")).append("%　净利率：").append(field(o, "netMargin"))
                .append("%　资产负债率：").append(field(o, "debtRatio")).append("%　流动比率：")
                .append(field(o, "currentRatio")).append("\n");
            sb.append("营收同比：").append(field(o, "revenueYoy")).append("%　净利同比：")
                .append(field(o, "netProfitYoy")).append("%　每股经营现金流：")
                .append(field(o, "opCashFlowPerShare")).append("\n");
            sb.append("总资产：").append(field(o, "totalAssets")).append("　净资产：")
                .append(field(o, "totalEquity"));
        }
        appendQuarterDerivations(sb, parsedRows);
        appendFundamentalStructure(sb, parsedRows);
        sb.append("\n\n说明：源接口对空值以 0 填充（0 可能表示未披露，不能据此判断真实为 0）；"
            + "period_type 由报告期月份推断。累计毛利率可由营收加权反推单季，"
            + "\n有 Q3 与半年报累计值时不要声称“本地数据无法独立复核”。");
        return ToolResult.ok(sb.toString());
    }

    /** 财报结构化 sidecar：让营收/净利同比等数字有稳定字段可引用。 */
    private static void appendFundamentalStructure(StringBuilder sb, List<JsonObject> rows) {
        JsonObject latest = null;
        String latestDate = null;
        for (var row : rows) {
            String date = row.getString("reportDate");
            if (date != null && (latestDate == null || date.compareTo(latestDate) > 0)) {
                latest = row;
                latestDate = date;
            }
        }
        if (latest == null) return;
        sb.append("\n结构化指标：{")
            .append("\"latestReportDate\":\"").append(latestDate).append("\",")
            .append("\"revenueYoy\":\"").append(pctField(latest, "revenueYoy")).append("\",")
            .append("\"netProfitYoy\":\"").append(pctField(latest, "netProfitYoy")).append("\",")
            .append("\"grossMargin\":\"").append(pctField(latest, "grossMargin")).append("\",")
            .append("\"netMargin\":\"").append(pctField(latest, "netMargin")).append("\",")
            .append("\"debtRatio\":\"").append(pctField(latest, "debtRatio")).append("\",")
            .append("\"revenueYi\":\"").append(yi(number(latest, "revenue") == null ? 0 : number(latest, "revenue"))).append("\",")
            .append("\"netProfitYi\":\"").append(yi(number(latest, "netProfit") == null ? 0 : number(latest, "netProfit"))).append("\",")
            .append("\"grossMarginByPeriod\":{").append(grossMarginByPeriod(rows)).append("}")
            .append("}");
    }

    private static String grossMarginByPeriod(List<JsonObject> rows) {
        var out = new java.util.LinkedHashMap<String, String>();
        for (var row : rows) {
            String date = row.getString("reportDate");
            if (date == null || date.length() < 7) continue;
            String period = switch (date.substring(5, 7)) {
                case "03" -> "Q1";
                case "06" -> "H1";
                case "09" -> "Q3";
                case "12" -> "FY";
                default -> null;
            };
            if (period == null) continue;
            String gm = pctField(row, "grossMargin");
            if (!"-".equals(gm)) out.put(date.substring(0, 4) + period, gm);
        }
        var sb = new StringBuilder();
        for (var e : out.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append('"').append(e.getKey()).append("\":\"").append(e.getValue()).append('"');
        }
        return sb.toString();
    }

    private static String pctField(JsonObject o, String key) {
        String v = field(o, key);
        if ("-".equals(v)) return "-";
        try {
            return String.format(Locale.ROOT, "%.2f%%", Double.parseDouble(v));
        } catch (NumberFormatException e) {
            return v;
        }
    }

    /**
     * 由累计报表反推单季：Q3 = 前三季累计 - 半年报累计。
     *
     * <p>本地财报接口只返回累计值，但这足以反推单季营收/净利/毛利率/净利率；
     * 工具直接给出结果，避免模型把“只有累计数”误说成“无法独立复核”。
     */
    private static void appendQuarterDerivations(StringBuilder sb, List<JsonObject> rows) {
        var byDate = new java.util.HashMap<String, JsonObject>();
        for (var row : rows) {
            String date = row.getString("reportDate");
            if (date != null) byDate.put(date, row);
        }
        for (var e : byDate.entrySet()) {
            String date = e.getKey();
            if (!date.endsWith("-09-30")) continue;
            String year = date.substring(0, 4);
            var h1 = byDate.get(year + "-06-30");
            if (h1 == null) continue;
            Double rev9 = number(e.getValue(), "revenue");
            Double rev6 = number(h1, "revenue");
            Double np9 = number(e.getValue(), "netProfit");
            Double np6 = number(h1, "netProfit");
            Double gm9 = number(e.getValue(), "grossMargin");
            Double gm6 = number(h1, "grossMargin");
            if (rev9 == null || rev6 == null || np9 == null || np6 == null
                || gm9 == null || gm6 == null || rev9 <= rev6) {
                continue;
            }
            double rev = rev9 - rev6;
            double np = np9 - np6;
            if (rev <= 0) continue;
            double gm = (rev9 * gm9 / 100 - rev6 * gm6 / 100) / rev * 100;
            double nm = np / rev * 100;
            sb.append("\n单季反推（").append(year).append("Q3，前三季累计−半年报）：")
                .append("营收 ").append(yi(rev)).append(" 亿元")
                .append("｜净利 ").append(yi(np)).append(" 亿元")
                .append("｜毛利率 ").append(String.format(Locale.ROOT, "%.2f%%", gm))
                .append("｜净利率 ").append(String.format(Locale.ROOT, "%.2f%%", nm));
        }
    }

    private static Double number(JsonObject o, String key) {
        Object v = o.get(key);
        if (v == null) return null;
        try {
            return Double.parseDouble(String.valueOf(v).replace(",", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String yi(double yuan) {
        return String.format(Locale.ROOT, "%.2f", yuan / 1e8);
    }

    private static String field(JsonObject o, String key) {
        Object v = o.get(key);
        return v == null ? "-" : String.valueOf(v);
    }

    private static String periodType(String reportDate) {
        if (reportDate == null || reportDate.length() < 7) return "报告期未知";
        return switch (reportDate.substring(5, 7)) {
            case "03" -> "Q1（推断）";
            case "06" -> "H1（推断）";
            case "09" -> "Q3（推断）";
            case "12" -> "FY（推断）";
            default -> "报告期未知";
        };
    }

    // ── 价格预警 ─────────────────────────────────────────────

    Tool listAlerts(AccountContext account) {
        return new Tool() {
            @Override public String name() { return "list_alerts"; }
            @Override public String description() {
                return "列出当前账户的价格预警（代码/名称/目标价/方向/是否已触发）。只读。";
            }
            @Override public String whenToUse() { return "用户问「我的预警/监控了哪些价格」时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                if (alerts == null) return ToolResult.failed("预警服务未注入（裁剪/测试场景）。");
                var list = alerts.list(account.accountId());
                if (list.isEmpty()) return ToolResult.ok("账户 " + account.accountName() + " 没有价格预警。");
                var sb = new StringBuilder("账户 ").append(account.accountName()).append(" 的价格预警：\n");
                for (var a : list) {
                    sb.append("- ").append(a.code()).append(" ").append(a.name() == null ? "" : a.name())
                        .append("｜").append(a.direction().equals("above") ? "高于" : "低于")
                        .append(" ").append(a.targetPrice().stripTrailingZeros().toPlainString())
                        .append("｜").append(a.triggered() ? "已触发" : "监控中").append('\n');
                }
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

    Tool createAlert(AccountContext account, com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "create_price_alert"; }
            @Override public String description() {
                return "为当前账户创建价格预警。写操作：会写入账户预警并需要确认；"
                    + "完全相同（代码+方向+目标价）的预警不会重复创建。";
            }
            @Override public String whenToUse() { return "用户明确要求「到了某价提醒我」时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.WRITE;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "股票代码"),
                    "target_price", Map.of("type", "number", "description", "目标价（>0）"),
                    "direction", Map.of("type", "string", "enum", List.of("above", "below"),
                        "description", "above=高于目标价提醒；below=低于目标价提醒"),
                    "name", Map.of("type", "string", "description", "名称（可选，缺省从股票索引取）")),
                    "required", List.of("code", "target_price", "direction"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return createAlertResult(account, market, args);
            }
        };
    }

    private ToolResult createAlertResult(AccountContext account, com.jujin.agent.storage.Market market,
                                         Map<String, Object> args) {
        if (alerts == null) return ToolResult.failed("预警服务未注入（裁剪/测试场景）。");
        String code = text(args.get("code"));
        if (code == null) return ToolResult.failed("缺少 code。");
        var m = com.jujin.agent.storage.Market.detect(code);
        String invalid = invalidCode(code, m);
        if (invalid != null) return ToolResult.failed(invalid);
        java.math.BigDecimal target = decimal(args.get("target_price"));
        if (target == null || target.signum() <= 0) return ToolResult.failed("target_price 必须 > 0。");
        String direction = text(args.get("direction"));
        if (direction == null) return ToolResult.failed("direction 必须是 above 或 below。");
        direction = direction.toLowerCase(Locale.ROOT);
        if (!direction.equals("above") && !direction.equals("below")) {
            return ToolResult.failed("direction 必须是 above 或 below。");
        }
        String name = text(args.get("name"));
        if (name == null && index != null) {
            try {
                var identity = index.getIdentity(code);
                if (identity != null && identity.name() != null && !identity.name().isBlank()) {
                    name = identity.name();
                }
            } catch (RuntimeException ignored) {
                // 名称只是展示，取不到就用代码
            }
        }
        if (name == null) name = code;
        for (var existing : alerts.list(account.accountId())) {
            if (existing.code().equals(code) && existing.direction().equals(direction)
                && existing.targetPrice().compareTo(target) == 0) {
                return ToolResult.ok("已存在相同预警（" + code + " " + direction + " "
                    + target.stripTrailingZeros().toPlainString() + "），未重复创建。");
            }
        }
        try {
            alerts.add(account.accountId(), code, name, target, direction);
        } catch (RuntimeException e) {
            return ToolResult.failed("创建预警失败：" + e.getMessage());
        }
        return ToolResult.ok("已创建预警：" + code + " " + name + "｜" + (direction.equals("above") ? "高于" : "低于")
            + " " + target.stripTrailingZeros().toPlainString() + "（账户 " + account.accountName() + "）");
    }

    Tool cancelAlert(AccountContext account) {
        return new Tool() {
            @Override public String name() { return "cancel_price_alert"; }
            @Override public String description() {
                return "取消当前账户某只股票的**全部**价格预警（按代码删除）。写操作，需要确认；"
                    + "没有该代码的预警时明确返回失败，不静默成功。";
            }
            @Override public String whenToUse() { return "用户明确要求「取消/删掉某只票的预警」时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.WRITE;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "股票代码")),
                    "required", List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                if (alerts == null) return ToolResult.failed("预警服务未注入（裁剪/测试场景）。");
                String code = text(args.get("code"));
                if (code == null) return ToolResult.failed("缺少 code。");
                long count = alerts.list(account.accountId()).stream()
                    .filter(a -> a.code().equals(code)).count();
                if (count == 0) {
                    return ToolResult.failed("账户 " + account.accountName() + " 没有 " + code + " 的价格预警（未修改）。");
                }
                try {
                    alerts.remove(account.accountId(), code);
                } catch (RuntimeException e) {
                    return ToolResult.failed("取消预警失败：" + e.getMessage());
                }
                return ToolResult.ok("已取消 " + code + " 的 " + count + " 条价格预警。");
            }
        };
    }

    // ── 指数代码别名 ─────────────────────────────────────────

    /** 一个指数的本地代码、腾讯/市场限定符号与展示名。 */
    private record IndexAlias(String localCode, String symbol, String name) { }

    /**
     * 指数别名 → 规范标识。
     *
     * <p>裸 {@code 000001} 不在这里：它是平安银行，不能因为“像指数”就改写；
     * 指数必须带 sh/sz 前缀或交易所后缀。{@code 399001}/{@code 399006} 是
     * 指数专用代码段，裸码也接受。
     */
    private static final Map<String, IndexAlias> INDEX_ALIASES = indexAliases();

    private static Map<String, IndexAlias> indexAliases() {
        var m = new LinkedHashMap<String, IndexAlias>();
        addIndex(m, new IndexAlias("000001", "sh000001", "上证指数"),
            "SH000001", "000001.SH", "000001.XSHG", "000001.SS");
        addIndex(m, new IndexAlias("399001", "sz399001", "深证成指"),
            "SZ399001", "399001.SZ", "399001.XSHE", "399001");
        addIndex(m, new IndexAlias("399006", "sz399006", "创业板指"),
            "SZ399006", "399006.SZ", "399006.XSHE", "399006");
        addIndex(m, new IndexAlias("000300", "sh000300", "沪深300"),
            "SH000300", "000300.SH", "000300.XSHG");
        addIndex(m, new IndexAlias("000905", "sh000905", "中证500"),
            "SH000905", "000905.SH", "000905.XSHG");
        addIndex(m, new IndexAlias("000016", "sh000016", "上证50"),
            "SH000016", "000016.SH", "000016.XSHG");
        addIndex(m, new IndexAlias("000906", "sh000906", "中证800"),
            "SH000906", "000906.SH", "000906.XSHG");
        return Map.copyOf(m);
    }

    private static void addIndex(Map<String, IndexAlias> target, IndexAlias alias, String... keys) {
        for (String key : keys) target.putIfAbsent(key, alias);
    }

    /** 识别显式指数代码；裸 000001 故意不识别（它是平安银行）。 */
    private static IndexAlias indexAlias(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String key = raw.strip().toUpperCase(Locale.ROOT).replace(" ", "");
        return INDEX_ALIASES.get(key);
    }

    /** 指数快照：市场限定符号直取，不按个股代码猜。 */
    private ToolResult renderIndexQuote(IndexAlias index) throws Exception {
        if (quotes == null) return ToolResult.failed("行情端口未注入（裁剪/测试场景）。");
        Map<String, com.jujin.agent.market.model.GlobalQuote> fetched;
        try {
            fetched = quotes.latestBySymbols(List.of(index.symbol()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failed("取指数行情被中断；请稍后重试。");
        } catch (Exception e) {
            return ToolResult.failed("取指数行情失败（可能限流/网络异常）：" + e.getMessage());
        }
        var q = findIndexQuote(fetched, index);
        if (q == null) return ToolResult.failed("未取到 " + index.name() + "（" + index.localCode()
            + "）的指数快照；可稍后重试，或核对代码。");
        return ToolResult.ok(formatQuote(index.name(), index.localCode(), q));
    }

    private Map<String, com.jujin.agent.market.model.GlobalQuote> fetchQuotes(
            List<String> codes, com.jujin.agent.storage.Market market) throws Exception {
        var regular = new ArrayList<String>();
        var indexes = new LinkedHashMap<String, IndexAlias>();
        for (String code : codes) {
            var index = indexAlias(code);
            if (index == null) regular.add(code);
            else indexes.put(code, index);
        }
        var out = new LinkedHashMap<String, com.jujin.agent.market.model.GlobalQuote>();
        if (!regular.isEmpty() && quotes != null) {
            out.putAll(quotes.latestBatch(regular, market));
        }
        if (!indexes.isEmpty() && quotes != null) {
            var symbols = indexes.values().stream().map(IndexAlias::symbol).distinct().toList();
            var fetched = quotes.latestBySymbols(symbols);
            for (var e : indexes.entrySet()) {
                var q = findIndexQuote(fetched, e.getValue());
                if (q != null) out.put(e.getKey(), q);
            }
        }
        return out;
    }

    private static com.jujin.agent.market.model.GlobalQuote findIndexQuote(
            Map<String, com.jujin.agent.market.model.GlobalQuote> fetched, IndexAlias index) {
        if (fetched == null || fetched.isEmpty()) return null;
        var q = fetched.get(index.localCode());
        if (q != null) return q;
        q = fetched.get(index.symbol());
        if (q != null) return q;
        for (var v : fetched.values()) {
            if (v != null && index.localCode().equals(v.code())) return v;
        }
        return null;
    }

    private static String formatQuote(String name, String code,
                                      com.jujin.agent.market.model.GlobalQuote q) {
        var sb = new StringBuilder();
        sb.append(name).append("（").append(code).append("）\n");
        sb.append("现价：").append(num(q.curPrice())).append("\n");
        if (q.changePctComputed() != null) {
            sb.append("涨跌幅：").append(q.changePctComputed()).append("%\n");
        }
        if (q.open() != null) sb.append("今开：").append(num(q.open()))
            .append("  昨收：").append(num(q.lastClose())).append("\n");
        if (q.high() != null) sb.append("最高：").append(num(q.high()))
            .append("  最低：").append(num(q.low())).append("\n");
        if (q.amount() != null) sb.append("成交额：").append(num(q.amount())).append(" 万元\n");
        return sb.toString().trim();
    }

    // ── 大盘概览（只读本地指数 K 线） ─────────────────────────

    /** {本地代码, 名称, 市场限定符号} —— 指数 K 线在 index 命名空间，与个股同码不冲突。 */
    private static final List<String[]> OVERVIEW_INDEXES = List.of(
        new String[]{"000001", "上证指数", "sh000001"},
        new String[]{"399001", "深证成指", "sz399001"},
        new String[]{"399006", "创业板指", "sz399006"});

    Tool marketOverview() {
        return new Tool() {
            @Override public String name() { return "get_market_overview"; }
            @Override public String description() {
                return "查大盘三大指数（上证/深证成指/创业板指）最近几个交易日的收盘与涨跌幅。"
                    + "\n\n**只读本地 quote.db 指数 K 线，不发网络请求**；指数 K 线源不提供真实成交额，"
                    + "本工具不展示成交额。某指数本地没有数据时会明确标注（缺失 ≠ 0）。"
                    + "实时单点行情/成交额用 get_quotes，收盘简报用 get_daily_briefing。";
            }
            @Override public String whenToUse() {
                return "用户问「最近大盘怎么样/这几天三大指数走势」且不需要盘中实时价时；"
                    + "单只股票/自选用 get_quotes，完整收盘简报用 get_daily_briefing。";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "date", Map.of("type", "string",
                        "description", "截止日期 YYYY-MM-DD（可选，默认最新可用日）"),
                    "limit", Map.of("type", "integer",
                        "description", "每个指数最多几个交易日（默认 3，最大 20）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderMarketOverview(args);
            }
        };
    }

    private ToolResult renderMarketOverview(Map<String, Object> args) {
        if (klines == null) return ToolResult.failed("K 线读取端口未注入（裁剪/测试场景）。");
        int limit = args.get("limit") instanceof Number n ? n.intValue() : 3;
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        boolean clamped = limit > 20;
        if (clamped) limit = 20;

        var today = marketToday(com.jujin.agent.storage.Market.CN);
        LocalDate asOf;
        try {
            asOf = text(args.get("date")) == null ? null : LocalDate.parse(text(args.get("date")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("date 必须是 YYYY-MM-DD。");
        }
        String note = "";
        if (asOf != null && asOf.isAfter(today)) {
            asOf = today;
            note = "（date 晚于今天，已按今天处理）";
        }
        if (asOf == null) {
            asOf = OVERVIEW_INDEXES.stream()
                .map(ix -> {
                    try {
                        // 指数与个股同码（000001=平安银行/上证指数）：这里必须读
                        // is_index=1 行集，否则拿个股日期代表指数会漏掉最新指数 K 线。
                        var d = klines.latestDateIndex(ix[0],
                            com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY);
                        if (d.isEmpty()) {
                            d = klines.latestDate(ix[0],
                                com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY);
                        }
                        return d.orElse(null);
                    } catch (RuntimeException e) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .max(java.util.Comparator.naturalOrder())
                .orElse(null);
            if (asOf == null) {
                return snapshotOverview(limit, note, clamped);
            }
        }

        final LocalDate effective = asOf;
        LocalDate from = effective.minusDays(limit * 3L + 15);
        var sb = new StringBuilder();
        sb.append("大盘概览 · 截至 ").append(asOf)
            .append(" · 每指数最多 ").append(limit).append(" 个交易日")
            .append(clamped ? "（limit 超过 20 已截断）" : "").append(note).append("\n");
        sb.append("说明：指数 K 线源不提供真实成交额，本视图不展示成交额；")
            .append("当日成交额见 get_daily_briefing / 行情快照。\n");
        var missing = new ArrayList<String>();
        int shown = 0;
        for (String[] ix : OVERVIEW_INDEXES) {
            List<com.jujin.agent.storage.KLineBar> bars;
            try {
                bars = klines.queryIndex(ix[0], com.jujin.agent.storage.Market.CN,
                    KlinePeriod.DAILY, from, asOf);
            } catch (RuntimeException e) {
                bars = List.of();
            }
            var sorted = new ArrayList<>(bars == null ? List.<com.jujin.agent.storage.KLineBar>of() : bars);
            sorted.removeIf(b -> b.date() == null || b.date().isAfter(effective));
            sorted.sort(java.util.Comparator.comparing(com.jujin.agent.storage.KLineBar::date));
            if (sorted.isEmpty()) {
                missing.add(ix[1] + "（" + ix[0] + "）");
                continue;
            }
            shown++;
            sb.append("\n").append(ix[1]).append("（").append(ix[0]).append("）\n");
            int start = Math.max(0, sorted.size() - limit);
            for (int i = sorted.size() - 1; i >= start; i--) {
                var b = sorted.get(i);
                String pct = "-";
                if (i > 0) {
                    var prev = sorted.get(i - 1).close();
                    if (prev != null && prev.signum() > 0 && b.close() != null) {
                        pct = String.format(java.util.Locale.ROOT, "%+.2f%%",
                            b.close().subtract(prev).multiply(java.math.BigDecimal.valueOf(100))
                                .divide(prev, 4, java.math.RoundingMode.HALF_UP).doubleValue());
                    }
                }
                sb.append("  ").append(b.date()).append("  收盘 ").append(num(b.close()))
                    .append("  涨跌 ").append(pct).append('\n');
            }
        }
        if (shown == 0) {
            return ToolResult.failed("截至 " + asOf + " 没有指数 K 线（本地缺："
                + String.join("、", missing)
                + "）。不传 date 可回退当前指数快照；指数历史 K 线走每日采集链路"
                + "（collectIndexes/定时任务），refresh_data 只刷个股行情、不含指数。");
        }
        if (!missing.isEmpty()) {
            sb.append("\n缺失：").append(String.join("、", missing))
                .append(" —— 本地无该指数 K 线（未用 0 代替）");
        }
        return ToolResult.ok(sb.toString().trim());
    }

    /**
     * 本地没有指数 K 线时的回退：只给三大指数的**当前快照**，不伪装成历史序列。
     *
     * <p>指数必须按 sh/sz 前缀直取；裸 {@code 000001} 是平安银行，不能用于上证指数。
     */
    private ToolResult snapshotOverview(int limit, String note, boolean clamped) {
        if (quotes == null) {
            return ToolResult.failed("本地没有指数 K 线，且行情端口未注入，无法回退当前快照。");
        }
        Map<String, com.jujin.agent.market.model.GlobalQuote> fetched;
        try {
            fetched = quotes.latestBySymbols(
                OVERVIEW_INDEXES.stream().map(ix -> ix[2]).toList());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failed("取指数当前快照被中断；请稍后重试。");
        } catch (Exception e) {
            return ToolResult.failed("本地没有指数 K 线，当前快照也取不到（可能限流/网络异常）："
                + e.getMessage());
        }
        var sb = new StringBuilder("大盘概览 · 当前快照（本地无历史指数 K 线，无法回答连续走势）")
            .append(note).append('\n');
        if (clamped) sb.append("（limit 超过 20 已截断；快照模式下不按 limit 截断）\n");
        var missing = new ArrayList<String>();
        int shown = 0;
        for (String[] ix : OVERVIEW_INDEXES) {
            var q = findIndexQuote(fetched, new IndexAlias(ix[0], ix[2], ix[1]));
            if (q == null) {
                missing.add(ix[1] + "（" + ix[0] + "）");
                continue;
            }
            shown++;
            sb.append("- ").append(ix[1]).append("（").append(ix[0]).append("）")
                .append("：现价 ").append(num(q.curPrice()));
            if (q.changePctComputed() != null) {
                sb.append("｜涨跌 ").append(String.format(java.util.Locale.ROOT, "%+.2f%%",
                    q.changePctComputed().doubleValue()));
            }
            if (q.amount() != null) {
                sb.append("｜成交额 ").append(String.format(java.util.Locale.ROOT, "%.1f 万",
                    q.amount().doubleValue()));
            }
            sb.append('\n');
        }
        if (shown == 0) {
            return ToolResult.failed("本地没有指数 K 线，当前快照也取不到（"
                + String.join("、", missing) + "）；请稍后重试或检查网络。");
        }
        if (!missing.isEmpty()) {
            sb.append("缺失：").append(String.join("、", missing))
                .append(" —— 本地无该指数数据（未用 0 代替）\n");
        }
        sb.append("说明：这是当前快照，不是历史走势；要连续历史需补指数 K 线"
            + "（走每日 collectIndexes/定时采集，refresh_data 不含指数）。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 批量报价 ────────────────────────────────────────────

    /** 批量报价取数（便于测试注入；生产实现走 LatestQuotePort.latestBatch）。 */
    @FunctionalInterface
    interface BatchQuotes {
        Map<String, com.jujin.agent.market.model.GlobalQuote> fetch(List<String> codes, com.jujin.agent.storage.Market market)
            throws Exception;
    }

    private ToolResult renderWatchlistQuotes(AccountContext account,
                                             com.jujin.agent.storage.Market market,
                                             BatchQuotes batch, Map<String, Object> args) {
        var requested = new ArrayList<String>();
        boolean explicit = args.get("codes") != null;
        if (explicit) {
            Object raw = args.get("codes");
            if (raw instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) requested.add(String.valueOf(o).strip());
                }
            } else if (!String.valueOf(raw).isBlank()) {
                for (String c : String.valueOf(raw).split("[,，、\\s]+")) {
                    if (!c.isBlank()) requested.add(c.strip());
                }
            }
        }
        String scopeNote = "";
        if (!explicit) {
            if (watchlist == null) return ToolResult.failed("自选端口未注入（裁剪/测试场景）。");
            var saved = watchlist.load(account.accountId(), market);
            if (saved == null || saved.isEmpty()) {
                return ToolResult.ok("当前账户（" + account.accountName() + "，" + market + "）自选为空。"
                    + "可先用 add_to_watchlist 添加；也可以直接给 codes 查指定代码的行情（不会改动自选）。");
            }
            requested.addAll(saved);
            scopeNote = "（来自当前账户自选）";
        }

        var seen = new java.util.LinkedHashSet<String>();
        var codes = new ArrayList<String>();
        var invalid = new ArrayList<String>();
        for (String c : requested) {
            if (!seen.add(c)) continue;
            var m = com.jujin.agent.storage.Market.detect(c);
            String err = invalidCode(c, m);
            if (err != null) {
                invalid.add(c);
                continue;
            }
            // 报价源统一按规范化代码返回；用户写 SH600519 / 0700.HK 时
            // 不先归一化会让 fetched.get(原始写法) 永远 miss，误报“缺少报价”。
            String normalized = indexAlias(c) == null
                ? com.jujin.agent.market.client.TickerNormalizer.normalize(c, m) : c;
            if (normalized == null || normalized.isBlank()) invalid.add(c);
            else codes.add(normalized);
        }
        if (codes.isEmpty()) {
            return ToolResult.failed("没有可查询的代码"
                + (invalid.isEmpty() ? "（codes 为空）。" : "：无效代码 " + invalid + "。"));
        }
        boolean truncated = codes.size() > 50;
        if (truncated) codes = new ArrayList<>(codes.subList(0, 50));

        var detected = new java.util.LinkedHashSet<com.jujin.agent.storage.Market>();
        for (String c : codes) detected.add(com.jujin.agent.storage.Market.detect(c));
        com.jujin.agent.storage.Market fetchMarket = detected.size() == 1 ? detected.iterator().next() : null;

        Map<String, com.jujin.agent.market.model.GlobalQuote> fetched;
        try {
            fetched = batch.fetch(codes, fetchMarket);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.failed("取行情被中断；请稍后重试。");
        } catch (Exception e) {
            return ToolResult.failed("批量取行情失败（可能限流/网络异常）：" + e.getMessage());
        }
        if (fetched == null || fetched.isEmpty()) {
            return ToolResult.failed("未取到任何报价（" + codes.size() + " 只；可能限流/网络异常）。");
        }

        var sb = new StringBuilder();
        sb.append("批量报价（账户 ").append(account.accountName()).append("，").append(market).append("）")
            .append(scopeNote).append("：请求 ").append(codes.size()).append(" 只，取到 ")
            .append(fetched.size()).append(" 只\n");
        var missing = new ArrayList<String>();
        for (String code : codes) {
            var q = fetched.get(code);
            if (q == null) {
                missing.add(code);
                continue;
            }
            sb.append("- ").append(code).append(" ").append(q.name() == null ? "" : q.name())
                .append("｜最新 ").append(num(q.curPrice()));
            if (q.changePctComputed() != null) {
                sb.append("｜涨跌 ").append(String.format(java.util.Locale.ROOT, "%+.2f%%",
                    q.changePctComputed().doubleValue()));
            } else {
                sb.append("｜涨跌 -");
            }
            sb.append("｜额 ").append(q.amount() == null ? "-"
                : String.format(java.util.Locale.ROOT, "%.1f 万", q.amount().doubleValue()));
            BigDecimal pe = q.peTtm() != null ? q.peTtm() : q.pe();
            sb.append("｜PE(TTM) ").append(pe == null ? "-" : pe.stripTrailingZeros().toPlainString())
                .append("｜PB ").append(q.pb() == null ? "-" : q.pb().stripTrailingZeros().toPlainString());
            BigDecimal cap = q.totalValue() != null ? q.totalValue() : q.marketCap();
            if (cap != null) sb.append("｜市值 ").append(cap.stripTrailingZeros().toPlainString()).append(" 亿");
            sb.append('\n');
        }
        if (!missing.isEmpty()) {
            sb.append("缺少报价：").append(String.join("、", missing)).append("（未用 0 代替）\n");
        }
        if (!invalid.isEmpty()) {
            sb.append("无效代码：").append(String.join("、", invalid)).append('\n');
        }
        if (truncated) {
            sb.append("（代码超过 50 个已截断，只查前 50 个）");
        }
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 交易日历 ────────────────────────────────────────────

    Tool marketStatus(com.jujin.agent.storage.Market contextMarket) {
        return new Tool() {
            @Override public String name() { return "get_market_status"; }
            @Override public String description() {
                return "按交易日历判断某天是否交易日，并给出上一/下一交易日。"
                    + "\n\n**只按日历判断，不联网、不判断盘中开闭市/实时行情状态**，"
                    + "也不编造开收盘时间。market 可选 CN/US/HK（默认当前上下文）。";
            }
            @Override public String whenToUse() {
                return "用户问「今天开市吗/是不是交易日/下一个交易日几号」时；"
                    + "只判交易日历，不代表行情涨跌；行情用 get_quotes / get_market_overview。";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "date", Map.of("type", "string", "description", "日期 YYYY-MM-DD（可选，默认今天）"),
                    "market", Map.of("type", "string", "enum", List.of("CN", "US", "HK"),
                        "description", "市场（可选，默认当前上下文市场）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderMarketStatus(contextMarket, args);
            }
        };
    }

    private ToolResult renderMarketStatus(com.jujin.agent.storage.Market contextMarket,
                                          Map<String, Object> args) {
        com.jujin.agent.storage.Market m = contextMarket;
        String rawMarket = text(args.get("market"));
        if (rawMarket != null) {
            try {
                m = com.jujin.agent.storage.Market.valueOf(rawMarket.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return ToolResult.failed("market 只支持 CN/US/HK。");
            }
        }
        LocalDate date;
        try {
            date = text(args.get("date")) == null ? marketToday(m) : LocalDate.parse(text(args.get("date")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("date 必须是 YYYY-MM-DD。");
        }

        boolean trading = com.jujin.agent.config.TradingCalendar.isTradingDay(date, m);
        var prev = com.jujin.agent.config.TradingCalendar.adjustToLastTradingDay(date.minusDays(1), m);
        var next = com.jujin.agent.config.TradingCalendar.adjustToNextTradingDay(date.plusDays(1), m);

        var sb = new StringBuilder();
        sb.append("市场状态 · ").append(m).append(" · ").append(date)
            .append("（").append(weekdayCn(date)).append("）\n");
        sb.append("是否交易日：").append(trading ? "是" : "否")
            .append(trading ? "" : "（周末/休市日）").append('\n');
        sb.append("上一交易日：").append(prev).append('\n');
        sb.append("下一交易日：").append(next).append('\n');
        sb.append("当前上下文市场：").append(contextMarket)
            .append("（本次按 ").append(m).append(" 判断）\n");
        String coverage = coverageWarning(date, m);
        if (coverage != null) sb.append("⚠ ").append(coverage).append('\n');
        sb.append("说明：只按本地交易日历判断交易日，不判断盘中开闭市，也不代表实时行情可用。");
        return ToolResult.ok(sb.toString());
    }

    private static String weekdayCn(LocalDate d) {
        return switch (d.getDayOfWeek()) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private static String coverageWarning(LocalDate date, com.jujin.agent.storage.Market market) {
        int y = date.getYear();
        return switch (market) {
            case CN -> (y < 2018 || y > 2029)
                ? "该日期不在 CN 完整假日表（2018–2029）内，工作日可能把未知假日当作交易日。" : null;
            case US -> (y < 2024 || y > 2030)
                ? "该日期不在 US 完整假日表（2024–2030）内，工作日可能把未知假日当作交易日。" : null;
            case HK -> y != 2024
                ? "HK 假日表只覆盖 2024 常见假日，其它年份只排除周末。" : null;
        };
    }

    // ── 参数/校验助手 ───────────────────────────────────────

    private static String text(Object v) { return ToolArgs.text(v); }

    private static java.math.BigDecimal decimal(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return java.math.BigDecimal.valueOf(n.doubleValue());
        try {
            return new java.math.BigDecimal(String.valueOf(v).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 允许带 sh/sz/bj/hk 前缀或 .SH/.SZ/.HK/.N/.O 后缀。 */
    private static String invalidCode(String code, com.jujin.agent.storage.Market market) {
        String c = code.strip();
        boolean ok = switch (market) {
            case CN -> c.matches("(?i)^(?:sh|sz|bj)?\\d{6}(?:\\.(?:sh|sz|bj))?$");
            case HK -> c.matches("(?i)^(?:hk)?\\d{5}(?:\\.hk)?$");
            case US -> c.matches("(?i)^[a-z]{1,6}(?:\\.(?:n|o))?$");
        };
        return ok ? null : "代码格式与识别到的市场（" + market + "）不符：" + code;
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
                index.ensureLoaded();
                if (index.size() == 0) {
                    // 首启 warmup/网络未就绪时，“没有匹配”会把数据未加载说成股票不存在。
                    return "股票列表尚未加载（行情索引为空，可能正在初始化或数据源未就绪）；"
                        + "这不是「没有这只股票」。稍后重试，或查看 Web /data 的数据准备状态。";
                }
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
        return ToolArgs.schema(properties, required);
    }
}
