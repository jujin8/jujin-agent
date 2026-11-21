package com.jujin.agent.abilities.market;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.account.AlertService;
import com.jujin.agent.account.WatchlistPort;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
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

    private final TencentQuoteClient quotes;
    private final NewsClient news;
    private final StockInfoIndex index;
    private final WatchlistPort watchlist;
    /** 历史 K 线（前复权/原始）—— 缺省可为 null（老测试/裁剪场景）。 */
    private final KlineReadPort klines;
    private final FundamentalPort fundamentals;
    private final AlertService alerts;
    /** 板块热度快照（quant 实现）；测试/裁剪场景可为 null。 */
    private final SectorHeatService sectorHeat;

    @Inject
    public MarketAbility(TencentQuoteClient quotes, NewsClient news, StockInfoIndex index,
                         WatchlistPort watchlist, KlineReadPort klines,
                         FundamentalPort fundamentals, AlertService alerts,
                         SectorHeatService sectorHeat) {
        this.quotes = quotes;
        this.news = news;
        this.index = index;
        this.watchlist = watchlist;
        this.klines = klines;
        this.fundamentals = fundamentals;
        this.alerts = alerts;
        this.sectorHeat = sectorHeat;
    }

    /** 兼容旧测试：历史/财报/预警/板块未注入时，对应工具返回可读的不可用说明。 */
    public MarketAbility(TencentQuoteClient quotes, NewsClient news, StockInfoIndex index,
                         WatchlistPort watchlist, KlineReadPort klines,
                         FundamentalPort fundamentals, AlertService alerts) {
        this(quotes, news, index, watchlist, klines, fundamentals, alerts, null);
    }

    public MarketAbility(TencentQuoteClient quotes, NewsClient news,
                         StockInfoIndex index, WatchlistPort watchlist) {
        this(quotes, news, index, watchlist, null, null, null, null);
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
        return java.util.List.of(getQuote(m), searchNews(m), searchStock(m),
            listWatchlist(a, m), addToWatchlist(a, m), removeFromWatchlist(a, m),
            priceHistory(m), fundamentalsTool(), listAlerts(a), createAlert(a, m), cancelAlert(a),
            marketOverview(), sectorHeatTool(), watchlistQuotes(a, m), marketStatus(m));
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
                if (q.amount() != null) sb.append("成交额：").append(q.amount()).append(" 万元\n");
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

    // ── 历史 K 线 ───────────────────────────────────────────

    Tool priceHistory(com.jujin.agent.storage.Market market) {
        return new Tool() {
            @Override public String name() { return "get_price_history"; }
            @Override public String description() {
                return "查询单只股票的历史 K 线（日/周/月）。默认前复权（qfq），可选原始价（raw）；"
                    + "输出日期/OHLC/成交量(手)/成交额(万元)，并给出数据最新日期。只读。";
            }
            @Override public String whenToUse() {
                return "用户问「最近走势/历史价格/某段时间涨跌」或需要历史序列时；实时现价用 get_quote";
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

        var today = LocalDate.now();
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
            bars = qfq ? klines.query(code, m, period, from, to)
                : klines.queryRaw(code, m, period, from, to);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取 K 线失败：" + e.getMessage());
        }
        var latest = klines.latestDate(code, m, period).orElse(null);
        if (bars == null || bars.isEmpty()) {
            return ToolResult.ok(code + " 在 " + from + ".." + to + " 没有 K 线（可能停牌/未上市/区间无交易日）"
                + (latest != null ? "；该标的现有数据最新到 " + latest : "") + note);
        }
        var sorted = new ArrayList<>(bars);
        sorted.sort(java.util.Comparator.comparing(com.jujin.agent.storage.KLineBar::date));
        int total = sorted.size();
        boolean truncated = total > limit;
        if (truncated) sorted = new ArrayList<>(sorted.subList(total - limit, total));

        var sb = new StringBuilder();
        sb.append(code).append("（").append(m).append("）").append(period.name())
            .append(qfq ? " 前复权" : " 原始价").append("：").append(from).append("..").append(to)
            .append("，共 ").append(total).append(" 根")
            .append(truncated ? "；仅显示最近 " + limit + " 根" : "")
            .append(clampedLimit ? "（limit 超过 500 已截断）" : "")
            .append(note).append("\n");
        if (latest != null) sb.append("数据最新日期：").append(latest).append("\n");
        sb.append("日期        开      高      低      收      成交量(手)    成交额(万元)\n");
        var fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd");
        for (var b : sorted) {
            sb.append(b.date().format(fmt)).append("  ")
                .append(num(b.open())).append("  ").append(num(b.high())).append("  ")
                .append(num(b.low())).append("  ").append(num(b.close())).append("  ")
                .append(b.volume()).append("  ").append(num(b.amount())).append('\n');
        }
        return ToolResult.ok(sb.toString().trim());
    }

    private static String num(java.math.BigDecimal v) {
        return v == null ? "-" : v.stripTrailingZeros().toPlainString();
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
                return "用户问「业绩怎么样/财报如何/估值基础」时；估值倍数用 get_quote";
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
                    "as_of", Map.of("type", "string",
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
        int quarters = args.get("quarters") instanceof Number n ? n.intValue() : 8;
        if (quarters < 1) return ToolResult.failed("quarters 必须 >= 1。");
        boolean clamped = quarters > 16;
        if (clamped) quarters = 16;
        var today = LocalDate.now();
        LocalDate asOf;
        try {
            asOf = text(args.get("as_of")) == null ? today : LocalDate.parse(text(args.get("as_of")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("as_of 必须是 YYYY-MM-DD。");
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
        for (String line : lines) {
            JsonObject o;
            try {
                o = JsonUtils.parseObject(line);
            } catch (RuntimeException e) {
                continue;
            }
            if (o == null) continue;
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
        sb.append("\n\n说明：源接口对空值以 0 填充（0 可能表示未披露，不能据此判断真实为 0）；"
            + "period_type 由报告期月份推断。");
        return ToolResult.ok(sb.toString());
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

    // ── 大盘概览（只读本地指数 K 线） ─────────────────────────

    /** {本地代码, 名称} —— 指数 K 线在 index 命名空间，与个股同码不冲突。 */
    private static final List<String[]> OVERVIEW_INDEXES = List.of(
        new String[]{"000001", "上证指数"},
        new String[]{"399001", "深证成指"},
        new String[]{"399006", "创业板指"});

    Tool marketOverview() {
        return new Tool() {
            @Override public String name() { return "get_market_overview"; }
            @Override public String description() {
                return "查大盘三大指数（上证/深证成指/创业板指）最近几个交易日的收盘、涨跌幅与成交额。"
                    + "\n\n**只读本地 quote.db 指数 K 线，不发网络请求**；某指数本地没有数据时会明确标注"
                    + "（缺失 ≠ 0）。实时单点行情用 get_quote。";
            }
            @Override public String whenToUse() {
                return "用户问「最近大盘怎么样/这几天指数走势」且不需要盘中实时价时";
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

        var today = LocalDate.now();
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
                        return klines.latestDate(ix[0], com.jujin.agent.storage.Market.CN,
                            KlinePeriod.DAILY).orElse(null);
                    } catch (RuntimeException e) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .max(java.util.Comparator.naturalOrder())
                .orElse(null);
            if (asOf == null) {
                return ToolResult.failed("本地没有任何指数 K 线（"
                    + String.join("/", OVERVIEW_INDEXES.stream().map(ix -> ix[0]).toList())
                    + "）；请先 refresh_data 采集行情。");
            }
        }

        final LocalDate effective = asOf;
        LocalDate from = effective.minusDays(limit * 3L + 15);
        var sb = new StringBuilder();
        sb.append("大盘概览 · 截至 ").append(asOf)
            .append(" · 每指数最多 ").append(limit).append(" 个交易日")
            .append(clamped ? "（limit 超过 20 已截断）" : "").append(note).append("\n");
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
                String amount = "-";
                if (b.amount() != null && b.amount().signum() > 0) {
                    amount = String.format(java.util.Locale.ROOT, "%.2f 亿",
                        b.amount().doubleValue() / 1e4);
                }
                sb.append("  ").append(b.date()).append("  收盘 ").append(num(b.close()))
                    .append("  涨跌 ").append(pct).append("  成交额 ").append(amount).append('\n');
            }
        }
        if (shown == 0) {
            return ToolResult.failed("截至 " + asOf + " 没有指数 K 线（本地缺：" + String.join("、", missing)
                + "）；请先 refresh_data 采集行情。");
        }
        if (!missing.isEmpty()) {
            sb.append("\n缺失：").append(String.join("、", missing))
                .append(" —— 本地无该指数 K 线（未用 0 代替）");
        }
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 板块热度（只读快照） ────────────────────────────────

    Tool sectorHeatTool() {
        return new Tool() {
            @Override public String name() { return "get_sector_heat"; }
            @Override public String description() {
                return "查板块热度快照：按涨跌幅排序的板块名称、涨跌幅、rankPercentile、领涨股。"
                    + "\n\n**只读本地快照，不触发采集**；没有快照时明确说明。";
            }
            @Override public String whenToUse() {
                return "用户问「今天哪些板块强/弱」「板块轮动」时";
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
                        "description", "日期 YYYY-MM-DD（可选，默认最新快照）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多显示几个板块（默认 20，最大 50）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderSectorHeat(args);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private ToolResult renderSectorHeat(Map<String, Object> args) {
        if (sectorHeat == null) return ToolResult.failed("板块热度服务未注入（裁剪/测试场景）。");
        int limit = args.get("limit") instanceof Number n ? n.intValue() : 20;
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        boolean clamped = limit > 50;
        if (clamped) limit = 50;

        var today = LocalDate.now();
        LocalDate date;
        try {
            date = text(args.get("date")) == null ? null : LocalDate.parse(text(args.get("date")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("date 必须是 YYYY-MM-DD。");
        }
        String note = "";
        if (date != null && date.isAfter(today)) {
            date = today;
            note = "（date 晚于今天，已按今天处理）";
        }

        java.util.Map<String, Object> map;
        try {
            map = date == null ? sectorHeat.getHeatMap() : sectorHeat.getHeatMapAsOf(date);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取板块快照失败：" + e.getMessage());
        }
        var sectors = map == null ? null : (List<Map<String, Object>>) map.get("sectors");
        String snapDate = map == null || map.get("date") == null ? "" : String.valueOf(map.get("date"));
        if ((sectors == null || sectors.isEmpty()) && date != null) {
            // 历史快照（JSONL）可能未保留：明确说明并回退最新，不假装"该日就是空的"
            try {
                map = sectorHeat.getHeatMap();
            } catch (RuntimeException e) {
                return ToolResult.failed("读取板块快照失败：" + e.getMessage());
            }
            sectors = map == null ? null : (List<Map<String, Object>>) map.get("sectors");
            snapDate = map == null || map.get("date") == null ? "" : String.valueOf(map.get("date"));
            if (sectors != null && !sectors.isEmpty()) {
                note = "（" + date + " 没有历史板块快照，以下为最新快照）";
            }
        }
        if (sectors == null || sectors.isEmpty()) {
            return ToolResult.ok("没有板块快照"
                + (snapDate.isBlank() ? "" : "（快照日期 " + snapDate + "）")
                + "：sector_snapshot 为空，需要先采集板块数据；本工具只读，不触发采集。" + note);
        }

        var sorted = new ArrayList<>(sectors);
        sorted.sort((a, b) -> Double.compare(
            ((Number) b.getOrDefault("changePct", 0d)).doubleValue(),
            ((Number) a.getOrDefault("changePct", 0d)).doubleValue()));
        int total = sorted.size();
        boolean truncated = total > limit;
        if (truncated) sorted = new ArrayList<>(sorted.subList(0, limit));

        var sb = new StringBuilder();
        sb.append("板块热度 · 快照 ").append(snapDate.isBlank() ? "日期未知" : snapDate)
            .append("（共 ").append(total).append(" 个板块")
            .append(truncated ? "，显示前 " + limit : "")
            .append(clamped ? "；limit 超过 50 已截断" : "").append("）")
            .append(note).append("\n");
        for (var m : sorted) {
            double change = ((Number) m.getOrDefault("changePct", 0d)).doubleValue();
            Object rp = m.get("rankPercentile");
            String rank = rp instanceof Number rn
                ? String.format(java.util.Locale.ROOT, "%.3f", rn.doubleValue()) : "-";
            Object leader = m.get("leader");
            sb.append("- ").append(m.get("name") == null ? "未命名" : m.get("name"))
                .append("｜涨跌 ").append(String.format(java.util.Locale.ROOT, "%+.2f%%", change))
                .append("｜分位 ").append(rank)
                .append("｜领涨 ").append(leader == null || String.valueOf(leader).isBlank() ? "无" : leader)
                .append('\n');
        }
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 自选批量报价 ────────────────────────────────────────

    /** 批量报价取数（便于测试注入；生产实现直接走 TencentQuoteClient.fetch）。 */
    @FunctionalInterface
    interface BatchQuotes {
        Map<String, com.jujin.agent.market.client.GlobalQuote> fetch(List<String> codes, com.jujin.agent.storage.Market market)
            throws Exception;
    }

    Tool watchlistQuotes(AccountContext account, com.jujin.agent.storage.Market market) {
        return watchlistQuotes(account, market, (codes, m) -> quotes.fetch(codes, m));
    }

    Tool watchlistQuotes(AccountContext account, com.jujin.agent.storage.Market market, BatchQuotes batch) {
        return new Tool() {
            @Override public String name() { return "get_watchlist_quotes"; }
            @Override public String description() {
                return "批量查自选股（或指定代码）的最新报价：代码/名称/最新价/涨跌幅/成交额/PE/PB。"
                    + "\n\n默认查当前账户、当前市场的自选；给 codes 时只查这些代码的行情，"
                    + "**不会改动自选**（最多 50 个，超出截断）。"
                    + "\n\n缺失报价会逐只列出（不用 0 代替）；整批取不到/限流/网络异常返回失败。";
            }
            @Override public String whenToUse() {
                return "用户问「我的自选今天怎么样」「这几只现在什么价」时；单只详情用 get_quote";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "codes", Map.of("type", "array", "items", Map.of("type", "string"),
                        "description", "代码列表（可选，最多 50；不传则用当前账户自选）"),
                    "scope", Map.of("type", "string", "enum", List.of("watchlist"),
                        "description", "可选：watchlist = 当前账户自选（默认）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderWatchlistQuotes(account, market, batch, args);
            }
        };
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
            if (err != null) invalid.add(c);
            else codes.add(c);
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

        Map<String, com.jujin.agent.market.client.GlobalQuote> fetched;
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
        sb.append("自选报价（账户 ").append(account.accountName()).append("，").append(market).append("）")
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
            sb.append("｜PE ").append(q.pe() == null ? "-" : q.pe().stripTrailingZeros().toPlainString())
                .append("｜PB ").append(q.pb() == null ? "-" : q.pb().stripTrailingZeros().toPlainString())
                .append('\n');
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
                return "用户问「今天开市吗/是不是交易日/下一个交易日几号」时";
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
            date = text(args.get("date")) == null ? LocalDate.now() : LocalDate.parse(text(args.get("date")));
        } catch (java.time.format.DateTimeParseException e) {
            return ToolResult.failed("date 必须是 YYYY-MM-DD。");
        }

        boolean trading = com.jujin.agent.storage.TradingCalendar.isTradingDay(date, m);
        var prev = com.jujin.agent.storage.TradingCalendar.adjustToLastTradingDay(date.minusDays(1), m);
        var next = com.jujin.agent.storage.TradingCalendar.adjustToNextTradingDay(date.plusDays(1), m);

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

    private static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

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
        return Map.of("type", "object", "properties", properties, "required", required);
    }
}
