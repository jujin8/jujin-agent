package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.quant.portfolio.Holding;
import com.jujin.agent.quant.portfolio.PortfolioAttributionCalculator;
import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.PortfolioValuation;
import com.jujin.agent.quant.portfolio.TradeSide;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.risk.PortfolioRiskService;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组合视角工具 —— 回答"我的钱现在什么风险"，而不是"这只票怎么看"。
 *
 * <p><b>为什么组合市值必须用行情、不能用成本价</b>：`PortfolioPort.state()` 的持仓估值走
 * 成本价（历史原因，见其注释）。用它算权重，得到的是"买入时的权重"，不是"现在的权重" ——
 * 一只翻倍的票权重早已翻倍，而成本口径看不出来。所以这里按**现价**重算市值；
 * 取不到行情的持仓用成本价兜底，并**在输出里标明哪几只是估算**。
 *
 * <p>相关性/回撤需要历史序列，从 {@link KlineReadPort} 取；样本不足时
 * {@link PortfolioRiskService#pearson} 返回 null —— **宁可不给，也不给噪声**。
 */
public final class PortfolioAbility implements com.jujin.agent.runtime.tool.Ability {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioAbility.class);

    /** 相关性/回撤用的历史长度（约 3 个月交易日）。 */
    private static final int HISTORY_DAYS = 60;

    /** 体检最多看几只（每只一次 light 诊断 = 12 次 LLM 调用，5 只已是重操作）。 */
    public static final int MAX_REVIEW = 5;

    /** 归因用的评分读取（测试可替换；生产包装 BatchScoringService）。 */
    interface AttributionScores {
        LocalDate latestDateOnOrBefore(LocalDate date);

        List<StockScore> query(LocalDate date, int topN, String strategy);
    }

    private final PortfolioPort portfolio;
    private final LatestQuotePort quotes;
    private final StockCatalogPort index;
    private final KlineReadPort klines;
    private final com.jujin.agent.assess.engine.DiagnosisPort diagnosis;
    private final StockClassificationPort classifications;
    private final SectorPerfPort sectorPerf;
    private final MarketCapPort marketCaps;
    private final AttributionScores scores;
    private final HostProfile host;

    @Inject
    public PortfolioAbility(PortfolioPort portfolio, LatestQuotePort quotes,
                            StockCatalogPort index, KlineReadPort klines,
                            com.jujin.agent.assess.engine.DiagnosisPort diagnosis,
                            StockClassificationPort classifications, SectorPerfPort sectorPerf,
                            MarketCapPort marketCaps, BatchScoringService batchScores,
                            HostProfile host) {
        this(portfolio, quotes, index, klines, diagnosis, classifications, sectorPerf,
            marketCaps, batchScores == null ? null : new AttributionScores() {
                @Override public LocalDate latestDateOnOrBefore(LocalDate date) {
                    return batchScores.latestScoreDateOnOrBefore(date);
                }
                @Override public List<StockScore> query(LocalDate date, int topN, String strategy) {
                    return batchScores.queryScores(date, topN, strategy);
                }
            }, host);
    }

    public PortfolioAbility(PortfolioPort portfolio, LatestQuotePort quotes,
                            StockCatalogPort index, KlineReadPort klines,
                            com.jujin.agent.assess.engine.DiagnosisPort diagnosis,
                            StockClassificationPort classifications, SectorPerfPort sectorPerf,
                            MarketCapPort marketCaps, BatchScoringService batchScores) {
        this(portfolio, quotes, index, klines, diagnosis, classifications, sectorPerf,
            marketCaps, batchScores, HostProfile.local());
    }

    /** 兼容旧装配/测试：只有行情与诊断，不具备归因数据。 */
    public PortfolioAbility(PortfolioPort portfolio, LatestQuotePort quotes,
                            StockCatalogPort index, KlineReadPort klines,
                            com.jujin.agent.assess.engine.DiagnosisPort diagnosis) {
        this(portfolio, quotes, index, klines, diagnosis, null, null, null, (AttributionScores) null);
    }

    PortfolioAbility(PortfolioPort portfolio, LatestQuotePort quotes,
                     StockCatalogPort index, KlineReadPort klines,
                     com.jujin.agent.assess.engine.DiagnosisPort diagnosis,
                     StockClassificationPort classifications, SectorPerfPort sectorPerf,
                     MarketCapPort marketCaps, AttributionScores scores) {
        this(portfolio, quotes, index, klines, diagnosis, classifications, sectorPerf,
            marketCaps, scores, HostProfile.local());
    }

    PortfolioAbility(PortfolioPort portfolio, LatestQuotePort quotes,
                     StockCatalogPort index, KlineReadPort klines,
                     com.jujin.agent.assess.engine.DiagnosisPort diagnosis,
                     StockClassificationPort classifications, SectorPerfPort sectorPerf,
                     MarketCapPort marketCaps, AttributionScores scores, HostProfile host) {
        this.portfolio = portfolio;
        this.quotes = quotes;
        this.index = index;
        this.klines = klines;
        this.diagnosis = diagnosis;
        this.classifications = classifications;
        this.sectorPerf = sectorPerf;
        this.marketCaps = marketCaps;
        this.scores = scores;
        this.host = host;
    }

    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "portfolio"; }
    @Override public String name() { return "组合管理"; }

    @Override public String description() { return "组合风险画像与持仓体检"; }
    @Override public String whenToUse() { return "用户问「我的整体风险/是不是押在一个方向」时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var a = com.jujin.agent.abilities.support.AbilityContexts.accountOf(ctx);
        var m = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        var tools = new java.util.ArrayList<>(java.util.List.of(
            portfolioRisk(a, m), holdingReview(a, m), listHoldings(a, m),
            recordTrade(a, m), portfolioAttribution(a, m)));
        if (host.isCloud()) {
            // Cloud 只做内容/诊断：保留持仓分析，去掉交易写入。
            tools.removeIf(t -> "record_trade".equals(t.name()));
        }
        return java.util.List.copyOf(tools);
    }

    // ── list_holdings ───────────────────────────────────────

    Tool listHoldings(AccountContext account, Market market) {
        return new Tool() {
            @Override public String name() { return "list_holdings"; }
            @Override public String description() {
                return "列出当前账户的虚拟组合持仓：现金、总资产、每只的代码/名称/股数/成本/最新价/市值/浮盈亏。"
                    + "只读，不修改组合。行情取不到的持仓按成本价估算并在输出里标明。";
            }
            @Override public String whenToUse() { return "用户问「我持有什么/现在值多少/赚了没」时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderHoldings(account, market);
            }
        };
    }

    private ToolResult renderHoldings(AccountContext account, Market market) {
        if (portfolio == null) return ToolResult.failed("组合端口未注入，无法读取持仓。");
        var state = portfolio.state(account.accountId());
        if (state == null) return ToolResult.failed("读取持仓失败：组合状态不可用。");
        var sb = new StringBuilder("账户 ").append(account.accountName()).append(" 的虚拟组合：\n");
        sb.append("现金：").append(state.cash().setScale(2, java.math.RoundingMode.HALF_UP)).append(" 元\n");
        if (state.holdings().isEmpty()) {
            sb.append("当前没有持仓。");
            return ToolResult.ok(sb.toString());
        }
        var valuation = PortfolioValuation.value(state.holdings(),
            code -> priceOf(code, market), state.cash());
        sb.append("\n持仓：\n");
        for (var p : valuation.positions()) {
            sb.append("- ").append(p.code()).append(" ").append(p.name())
                .append("｜").append(p.shares()).append(" 股")
                .append("｜成本 ").append(p.costBasis() == null
                    ? "—" : p.costBasis().stripTrailingZeros().toPlainString())
                .append("｜最新 ").append(amount(p.price()))
                .append("｜市值 ").append(amount(p.marketValue()))
                .append("｜浮盈亏 ").append(signedAmount(p.pnl()))
                .append('\n');
        }
        sb.append("总资产（现金+按现价持仓）：").append(amount(valuation.totalValue())).append(" 元");
        if (!valuation.estimatedCodes().isEmpty()) {
            sb.append("\n⚠ 行情不可用、按成本价估算的持仓：")
                .append(String.join(", ", valuation.estimatedCodes()));
        }
        return ToolResult.ok(sb.toString());
    }

    // ── portfolio_attribution ───────────────────────────────

    Tool portfolioAttribution(AccountContext account, Market market) {
        return new Tool() {
            @Override public String name() { return "portfolio_attribution"; }
            @Override public String description() {
                return "组合级归因：按行业拆解当前持仓在窗口内的收益贡献（配置效应 + 选股效应），"
                    + "并接上板块时间序列（行业收益/多窗口走势）与成分股评分（持仓 vs 行业）。"
                    + "\n\n**口径**：基于**当前持仓**回溯，假设窗口内未调仓、现金不变；"
                    + "不是交易级归因，不能回答「每次买卖各赚多少」。"
                    + "行业收益来自 daily_universe 逐日序列（与 sector_trend 同源），基准为全市场同行业成分。"
                    + "\n\n**输入**：当前账户持仓；只支持 CN。"
                    + "\n\n**注意**：无行情/窗口不足的持仓会被跳过并在输出中计数。";
            }
            @Override public String whenToUse() {
                return "用户问「这段时间我的收益主要来自哪些行业/选股还是配置」时；"
                    + "只看风险用 portfolio_risk，逐票诊断用 holding_review";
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
                        "description", "分析截止日 YYYY-MM-DD（可选，默认最近完整交易日）"),
                    "window", Map.of("type", "integer",
                        "description", "回看交易日数（默认 20，范围 1–60）"),
                    "weighting", Map.of("type", "string",
                        "enum", List.of("equal", "mcap"),
                        "description", "基准行业收益的加权方式（默认 mcap；缺市值回退 equal）"),
                    "limit", Map.of("type", "integer",
                        "description", "展示前 N 个持仓行业（默认 8，最大 30）"),
                    "includeTrend", Map.of("type", "boolean",
                        "description", "是否附持仓行业的 5/20/60 日走势（默认 true）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runAttribution(account, market, args);
            }
        };
    }

    private ToolResult runAttribution(AccountContext account, Market market,
                                      Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("portfolio_attribution 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (portfolio == null) return ToolResult.failed("组合端口未注入，无法读取持仓。");
        if (sectorPerf == null || classifications == null) {
            return ToolResult.failed("板块归因数据未就绪（SectorPerfPort/StockClassificationPort 未注入）。");
        }
        var state = portfolio.state(account.accountId());
        if (state == null) return ToolResult.failed("读取持仓失败：组合状态不可用。");
        if (state.holdings().isEmpty()) {
            return ToolResult.ok("账户 " + account.accountName()
                + " 当前没有持仓（现金 " + money(state.cash().doubleValue())
                + " 元），无法做组合归因。先用 record_trade 记入持仓，或等有持仓后再看。");
        }

        LocalDate date;
        try {
            date = parseDateArg(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date != null && date.isAfter(MarketTime.today())) {
            return ToolResult.failed("date 不能晚于今天。");
        }
        int window = intArg(args, "window", 20);
        if (window < 1) return ToolResult.failed("window 必须 >= 1。");
        if (window > 60) window = 60;
        String weightingRaw = text(args.get("weighting"));
        boolean mcap = weightingRaw == null || "mcap".equalsIgnoreCase(weightingRaw);
        if (weightingRaw != null && !"equal".equalsIgnoreCase(weightingRaw) && !mcap) {
            return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        }
        int top = intArg(args, "limit", intArg(args, "top", 8));
        if (top < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (top > 30) top = 30;
        boolean includeTrend = boolArg(args, "includeTrend", true);

        var historyOpt = sectorPerf.history(date, window);
        if (historyOpt.isEmpty() || historyOpt.get().days() < 1) {
            return ToolResult.failed("没有足够的行情快照（daily_universe 至少需要 2 个完整交易日）。");
        }
        var history = historyOpt.get();
        LocalDate end = history.dates().get(history.days() - 1);

        var capsInfo = marketCaps == null ? null : marketCaps.marketCaps(end).orElse(null);
        boolean capsFallback = mcap && (capsInfo == null || capsInfo.byCode().isEmpty());
        boolean useMcap = mcap && !capsFallback;
        var caps = useMcap ? capsInfo.byCode() : Map.<String, Double>of();

        var scoreByCode = new LinkedHashMap<String, StockScore>();
        LocalDate scoreDate = null;
        if (scores != null) {
            scoreDate = scores.latestDateOnOrBefore(end);
            if (scoreDate != null) {
                for (var s : scores.query(scoreDate, 0, null)) scoreByCode.put(s.code(), s);
            }
        }

        var inputs = new ArrayList<PortfolioAttributionCalculator.HoldingInput>();
        for (var h : state.holdings()) {
            String industry = industryOf(h.code(), market);
            if (industry == null || industry.isBlank()) industry = "未分类";
            Double endPrice = lastClose(h.code(), market, end);
            inputs.add(new PortfolioAttributionCalculator.HoldingInput(
                h.code(), h.name(), h.shares(), endPrice == null ? 0 : endPrice, industry));
        }

        var result = PortfolioAttributionCalculator.compute(inputs,
            state.cash().doubleValue(), history, classifications, caps, useMcap,
            scoreByCode, new int[]{5, 20, 60});

        String weightLabel = useMcap ? "市值加权" : "等权";
        var sb = new StringBuilder();
        sb.append("组合归因（账户 ").append(account.accountName()).append("｜")
            .append(result.start()).append(" ~ ").append(result.end())
            .append("｜").append(result.days()).append(" 个交易日）\n");
        sb.append("期初资产 ").append(money(result.startTotal()))
            .append("｜期末 ").append(money(result.endTotal()))
            .append("｜组合收益 ").append(pctS(result.portfolioReturn())).append('\n');
        sb.append("基准（全市场").append(weightLabel).append("）")
            .append(pctS(result.benchmarkReturn()));
        if (Double.isFinite(result.benchmarkReturn())) {
            sb.append("｜超额 ").append(pctS(result.portfolioReturn() - result.benchmarkReturn()));
        }
        sb.append('\n');
        sb.append("现金 ").append(pctPlain(result.cashWeight()))
            .append("｜持仓 ").append(state.holdings().size()).append(" 只")
            .append("｜有行情 ").append(state.holdings().size() - result.skipped())
            .append("｜跳过 ").append(result.skipped()).append('\n');

        var withHoldings = result.industries().stream()
            .filter(i -> i.holdings() > 0).toList();
        var without = result.industries().stream()
            .filter(i -> i.holdings() == 0).toList();
        int show = Math.min(top, withHoldings.size());
        sb.append("\n行业拆解（按贡献降序，展示 ").append(show).append(" 个持仓行业）：\n");
        sb.append("行业｜组合权重｜基准权重｜行业收益｜配置效应｜选股效应｜贡献｜持仓aigu｜行业aigu\n");
        for (int i = 0; i < show; i++) {
            var r = withHoldings.get(i);
            sb.append(r.industry())
                .append("｜").append(pctPlain(r.pWeight()))
                .append("｜").append(pctPlain(r.bWeight()))
                .append("｜").append(pctS(r.pReturn()))
                .append("｜").append(pctS(r.allocation()))
                .append("｜").append(pctS(r.selection()))
                .append("｜").append(pctS(r.contribution()))
                .append("｜").append(scoreCol(r.pAigu()))
                .append("｜").append(scoreCol(r.bAigu()))
                .append('\n');
        }
        if (withHoldings.size() > show) {
            double rest = 0;
            for (int i = show; i < withHoldings.size(); i++) rest += withHoldings.get(i).contribution();
            sb.append("…另有 ").append(withHoldings.size() - show)
                .append(" 个持仓行业未展示，贡献合计 ").append(pctS(rest)).append('\n');
        }
        double otherAllocation = 0;
        if (!without.isEmpty()) {
            for (var r : without) otherAllocation += r.allocation();
            sb.append("其余 ").append(without.size())
                .append(" 个无持仓行业的配置效应合计 ").append(pctS(otherAllocation)).append('\n');
        }
        double totalContribution = 0;
        for (var r : result.industries()) totalContribution += r.contribution();
        sb.append("归因合计：贡献 ").append(pctS(totalContribution))
            .append("（组合收益 ").append(pctS(result.portfolioReturn())).append("）\n");

        var topHoldings = result.holdings().stream().limit(Math.min(5, top)).toList();
        if (!topHoldings.isEmpty()) {
            sb.append("\n个股贡献（前 ").append(topHoldings.size()).append("）：\n");
            for (var h : topHoldings) {
                sb.append(h.code()).append(' ').append(h.name()).append(' ').append(h.industry())
                    .append("｜权重 ").append(pctPlain(h.weight()))
                    .append("｜收益 ").append(pctS(h.returnPct()))
                    .append("｜贡献 ").append(pctS(h.contribution()))
                    .append("｜aigu ").append(scoreCol(h.aigu()))
                    .append('\n');
            }
        }

        if (includeTrend && !result.trends().isEmpty()) {
            sb.append("\n行业走势（持仓行业，基准 ").append(weightLabel).append("）：\n");
            int n = 0;
            for (var t : result.trends()) {
                if (n++ >= 5) break;
                sb.append(t.industry()).append("：");
                boolean first = true;
                for (var e : t.returns().entrySet()) {
                    if (!first) sb.append("｜");
                    first = false;
                    sb.append(e.getKey()).append("日 ").append(pctS(e.getValue()));
                    if (e.getKey() == result.days() && t.rank() > 0) {
                        sb.append("（同类 ").append(t.rank()).append('/').append(t.peers()).append("）");
                    }
                }
                sb.append('\n');
            }
        }

        sb.append("\n说明：基于当前持仓回溯（假设窗口内未调仓、现金不变），不是交易级归因；")
            .append("行业收益来自 daily_universe 逐日序列（与 sector_trend 同源），基准为全市场同行业成分")
            .append(useMcap ? "、按总市值加权" : "、等权")
            .append("；");
        if (scoreDate == null) {
            sb.append("该日期前没有批量评分，评分列显示 —；");
        } else {
            sb.append("评分为 ").append(scoreDate).append(" 的批量结果（不晚于分析日）；");
        }
        if (capsFallback) sb.append("市值数据不可用，基准已回退等权；");
        if (result.skipped() > 0) {
            sb.append("跳过的 ").append(result.skipped()).append(" 只持仓在窗口内缺少完整行情；");
        }
        sb.append("配置效应=(组合权重−基准权重)×基准收益，选股效应=组合权重×(组合收益−基准收益)。");
        return ToolResult.ok(sb.toString().trim());
    }

    private Double lastClose(String code, Market market, LocalDate end) {
        try {
            var bars = klines.query(code, market, end.minusDays(15), end);
            for (int i = bars.size() - 1; i >= 0; i--) {
                var c = bars.get(i).close();
                if (c != null && c.signum() > 0) return c.doubleValue();
            }
        } catch (Exception e) {
            LOG.debug("归因取收盘价失败 {}: {}", code, e.getMessage());
        }
        return null;
    }

    private static LocalDate parseDateArg(Object raw) { return ToolArgs.parseDate(raw); }

    private static int intArg(Map<String, Object> args, String key, int def) {
        return ToolArgs.intArg(args, key, def);
    }

    private static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        return ToolArgs.boolArg(args, key, def);
    }

    private static String pctS(double v) {
        return Double.isFinite(v)
            ? String.format(java.util.Locale.ROOT, "%+.2f%%", v * 100) : "—";
    }

    private static String pctPlain(double v) {
        return Double.isFinite(v)
            ? String.format(java.util.Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    private static String money(double v) {
        return String.format(java.util.Locale.ROOT, "%,.2f", v);
    }

    private static String amount(BigDecimal v) {
        return v == null ? "—" : String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String signedAmount(BigDecimal v) {
        return v == null ? "—" : String.format(java.util.Locale.ROOT, "%+.2f", v);
    }

    private static String scoreCol(double v) {
        return v > 0 ? String.format(java.util.Locale.ROOT, "%.1f", v) : "—";
    }

    // ── record_trade ────────────────────────────────────────

    Tool recordTrade(AccountContext account, Market market) {
        return new Tool() {
            @Override public String name() { return "record_trade"; }
            @Override public String description() {
                return "在**虚拟组合**里手工记一笔买入/卖出（不接券商、不产生真实委托）："
                    + "校验现金/持仓（禁卖空/超卖），费用按 A 股模型，落盘到当前账户组合。"
                    + "写操作：会修改账户组合并需要确认。价格缺省时用当前行情；失败不落盘。";
            }
            @Override public String whenToUse() {
                return "用户明确要求「记一笔买入/卖出」「把持仓改成…」且理解这是模拟记账时";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.WRITE;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string", "description", "股票代码，如 600519"),
                    "side", Map.of("type", "string", "enum", List.of("BUY", "SELL"),
                        "description", "BUY 买入 / SELL 卖出"),
                    "shares", Map.of("type", "integer", "description", "股数（正整数）"),
                    "price", Map.of("type", "number",
                        "description", "成交价（可选；缺省用最新行情）"),
                    "name", Map.of("type", "string", "description", "名称（可选；缺省从股票索引取）"),
                    "reason", Map.of("type", "string", "description", "备注（可选）")),
                    "required", List.of("code", "side", "shares"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return recordTradeResult(account, args);
            }
        };
    }

    private ToolResult recordTradeResult(AccountContext account, Map<String, Object> args) {
        if (portfolio == null) return ToolResult.failed("组合端口未注入，无法记账。");
        String code = text(args.get("code"));
        if (code == null) return ToolResult.failed("缺少 code。");
        TradeSide side;
        try {
            side = TradeSide.valueOf(String.valueOf(args.get("side")).strip().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return ToolResult.failed("side 必须是 BUY 或 SELL。");
        }
        if (!(args.get("shares") instanceof Number n) || n.intValue() <= 0) {
            return ToolResult.failed("shares 必须是正整数。");
        }
        int shares = ((Number) args.get("shares")).intValue();
        Object rawPrice = args.get("price");
        BigDecimal price = decimal(rawPrice);
        boolean priceSupplied = rawPrice != null
            && !(rawPrice instanceof String s && s.isBlank());
        if (priceSupplied && price == null) return ToolResult.failed("price 必须是合法数字。");
        if (price != null && price.signum() <= 0) return ToolResult.failed("price 必须 > 0。");

        Market m = Market.detect(code);
        String name = text(args.get("name"));
        if (name == null && index != null) {
            try {
                var identity = index.getIdentity(code);
                if (identity != null && identity.name() != null && !identity.name().isBlank()) {
                    name = identity.name();
                }
            } catch (RuntimeException ignored) {
                // 名称只是展示，取不到就用代码；不能因为索引/网络失败挡住记账
            }
        }
        if (name == null) name = code;

        if (price == null) {
            if (quotes == null) return ToolResult.failed("缺少 price，且行情客户端未注入。");
            try {
                var q = quotes.latest(StockIdentity.of(code, m));
                if (q == null || q.curPrice() == null || q.curPrice().signum() <= 0) {
                    return ToolResult.failed("未取到 " + code + " 的行情，无法确定成交价；请显式提供 price。");
                }
                price = q.curPrice();
            } catch (Exception e) {
                return ToolResult.failed("取行情失败（" + e.getMessage() + "）；请显式提供 price。");
            }
        }

        int before = heldShares(account.accountId(), code);
        try {
            var trade = portfolio.recordTrade(account.accountId(), code, name, side, shares, price, m,
                text(args.get("reason")));
            if (trade == null) return ToolResult.failed("记账未成交（组合返回空）。");
            var after = portfolio.state(account.accountId());
            int afterShares = after == null ? 0 : after.holdings().stream()
                .filter(h -> h.code().equals(code)).mapToInt(Holding::shares).sum();
            var sb = new StringBuilder("已记账（虚拟组合，不接券商）：\n");
            sb.append(side == TradeSide.BUY ? "买入 " : "卖出 ")
                .append(code).append(" ").append(name).append("：").append(shares).append(" 股 @ ")
                .append(price.stripTrailingZeros().toPlainString()).append("\n");
            sb.append("费用：").append(trade.fee().toPlainString()).append(" 元\n");
            sb.append("持仓：").append(before).append(" → ").append(afterShares).append(" 股\n");
            if (after != null) {
                sb.append("现金余额：").append(after.cash().setScale(2, java.math.RoundingMode.HALF_UP)).append(" 元");
            }
            return ToolResult.ok(sb.toString());
        } catch (IllegalArgumentException e) {
            return ToolResult.failed("记账失败（未落盘）：" + e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.failed("记账失败：" + e.getMessage());
        }
    }

    private int heldShares(String accountId, String code) {
        var state = portfolio.state(accountId);
        if (state == null) return 0;
        return state.holdings().stream().filter(h -> h.code().equals(code))
            .mapToInt(Holding::shares).sum();
    }

    private static String text(Object v) { return ToolArgs.text(v); }

    private static BigDecimal decimal(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try {
            return new BigDecimal(String.valueOf(v).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ── portfolio_risk ──────────────────────────────────────

    Tool portfolioRisk(AccountContext account, Market market) {
        return new Tool() {
            @Override public String name() { return "portfolio_risk"; }
            @Override public String description() {
                return "看当前账户的**组合层面**风险：集中度、行业暴露、两两相关性、历史最大回撤。"
                    + "用户问「我这几只票风险大吗」「我的钱是不是押在一个方向上」时用。"
                    + "这是组合视角；单只票的深挖请用 deep_diagnosis，多持仓逐票体检用 holding_review。";
            }
            @Override public String whenToUse() { return "用户问「我这几只票风险大吗/是不是押在一个方向」"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "limit", Map.of("type", "integer",
                        "description", "只报前 N 大持仓的明细（可选，默认 10）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                int topN = args.get("limit") instanceof Number n ? n.intValue()
                    : args.get("topN") instanceof Number n ? n.intValue() : 10;

                var state = portfolio.state(account.accountId());
                if (state.holdings().isEmpty()) {
                    return "当前账户（" + account.accountName() + "）没有持仓，组合风险无从谈起。"
                        + "现金 " + state.cash().setScale(0, java.math.RoundingMode.HALF_UP) + " 元。";
                }

                var valuation = PortfolioValuation.value(state.holdings(),
                    code -> priceOf(code, market), state.cash());
                var positions = new ArrayList<PortfolioRiskService.Position>();
                var priceSeries = new LinkedHashMap<String, List<Double>>();

                for (var p : valuation.positions()) {
                    positions.add(new PortfolioRiskService.Position(
                        p.code(), p.name(), p.marketValue().doubleValue(),
                        industryOf(p.code(), market)));
                    var closes = closesOf(p.code(), market);
                    if (closes.size() >= PortfolioRiskService.MIN_RETURNS + 1) {
                        priceSeries.put(p.code(), closes);
                    }
                }

                var base = PortfolioRiskService.analyze(positions, state.cash().doubleValue());
                var weights = new LinkedHashMap<String, Double>();
                base.weights().forEach(e -> weights.put(e.getKey(), e.getValue()));
                var report = PortfolioRiskService.withMarketStats(base, priceSeries, weights);

                return format(account, report, topN, valuation.estimatedCodes());
            }
        };
    }

    // ── 取数 ────────────────────────────────────────────────

    /** 现价；取不到返回 null（PortfolioValuation 会回退成本价并标记估算）。 */
    private BigDecimal priceOf(String code, Market market) {
        try {
            var q = quotes.latest(StockIdentity.of(code, market));
            if (q != null && q.curPrice() != null && q.curPrice().signum() > 0) {
                return q.curPrice();
            }
        } catch (Exception e) {
            LOG.debug("取行情失败 {}: {}", code, e.getMessage());
        }
        return null;
    }

    private String industryOf(String code, Market market) {
        if (classifications != null) {
            var m = classifications.of(code).orElse(null);
            if (m != null && m.industry() != null && !m.industry().isBlank()) {
                return m.industry();
            }
        }
        try {
            var info = index.getCore(StockIdentity.of(code, market));
            return info == null ? null : info.industry();
        } catch (Exception e) {
            return null;
        }
    }

    private List<Double> closesOf(String code, Market market) {
        var out = new ArrayList<Double>();
        try {
            LocalDate to = MarketTime.today();
            LocalDate from = to.minusDays(HISTORY_DAYS * 2L);   // 留出非交易日
            List<KLineBar> bars = klines.query(code, market, from, to);
            for (var b : bars) {
                if (b.close() != null && b.close().signum() > 0) out.add(b.close().doubleValue());
            }
        } catch (Exception e) {
            LOG.debug("取K线失败 {}: {}", code, e.getMessage());
        }
        return out;
    }

    // ── holding_review ──────────────────────────────────────

    Tool holdingReview(AccountContext account, Market market) {
        return new Tool() {
            @Override public String name() { return "holding_review"; }
            @Override public String description() {
                return "持仓体检：对每只持仓跑一次 light 诊断，再把**权重与诊断结论**交叉比对，"
                    + "找出单看一只票看不出来的矛盾（重仓却看空、仓位与建议差距大、全是 HOLD 等）。"
                    + "\n\n成本：每只 12 次 LLM 调用，最多 " + MAX_REVIEW + " 只（按权重取前几只）——"
                    + " 属于重操作，用户明确要「体检/检查我的持仓」时才用。"
                    + "只要整体风险不要逐票结论，用 portfolio_risk（零 LLM）。";
            }
            @Override public String whenToUse() { return "用户明确要「体检持仓」；它逐票跑诊断，成本高"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "limit", Map.of("type", "integer",
                        "description", "体检前 N 大持仓（可选，默认 3，上限 " + MAX_REVIEW + "）"),
                    "style", Map.of("type", "string",
                        "description", "投资风格覆盖（可选，如 value/momentum）")));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                int topN = args.get("limit") instanceof Number n ? n.intValue()
                    : args.get("topN") instanceof Number n ? n.intValue() : 3;
                topN = Math.max(1, Math.min(topN, MAX_REVIEW));
                String style = args.get("style") == null ? null : String.valueOf(args.get("style")).trim();

                var state = portfolio.state(account.accountId());
                if (state.holdings().isEmpty()) {
                    return ToolResult.ok("当前账户（" + account.accountName() + "）没有持仓，无需体检。");
                }

                // 先按现价算权重（与 portfolio_risk 同一口径；现金为负时按 0 计）
                BigDecimal cash = state.cash().signum() > 0 ? state.cash() : BigDecimal.ZERO;
                var valuation = PortfolioValuation.value(state.holdings(),
                    code -> priceOf(code, market), cash);
                var priced = new ArrayList<>(valuation.positions());
                priced.sort((a, b) -> Double.compare(
                    b.marketValue().doubleValue(), a.marketValue().doubleValue()));

                var toReview = priced.stream().limit(topN).toList();
                var inputs = new ArrayList<com.jujin.agent.quant.risk.HoldingReview.Holding>();
                var sb = new StringBuilder();
                sb.append("持仓体检（账户：").append(account.accountName())
                    .append("，逐票 light 诊断 + 权重交叉比对）\n");
                sb.append("共 ").append(state.holdings().size()).append(" 只持仓，本次体检前 ")
                    .append(toReview.size()).append(" 大。\n");

                for (var p : toReview) {
                    double weight = p.weight();
                    try {
                        // 体检逐票只看结论，进度按"票"汇报（不是按 DAG 节点）
                        var r = diagnosis.light(account.accountId(), p.code(), market, style, null);
                        inputs.add(new com.jujin.agent.quant.risk.HoldingReview.Holding(
                            p.code(), p.name(), weight,
                            r == null || r.decision() == null ? null : r.decision().name(),
                            r == null || r.confidence() == null ? null : r.confidence().doubleValue(),
                            r == null || r.position() == null ? null : r.position().doubleValue()));
                        sb.append(String.format("  · %s 权重 %.1f%% → %s%n", p.code(), weight * 100,
                            r == null || r.decision() == null ? "诊断无结论"
                                : r.decision().name()
                                  + (r.confidence() == null ? "" :
                                     String.format("（置信度 %.0f%%）", r.confidence().doubleValue()))));
                    } catch (Exception ex) {
                        LOG.warn("体检诊断失败 {}: {}", p.code(), ex.getMessage());
                        sb.append("  · ").append(p.code()).append(" 诊断失败（")
                            .append(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage())
                            .append("）—— 该只未参与比对\n");
                    }
                }

                double cashPct = valuation.totalValue().signum() > 0
                    ? valuation.cash().doubleValue() / valuation.totalValue().doubleValue() : 0;
                var findings = com.jujin.agent.quant.risk.HoldingReview.sorted(
                    com.jujin.agent.quant.risk.HoldingReview.evaluate(inputs, cashPct));

                sb.append("\n").append(com.jujin.agent.quant.risk.HoldingReview.summary(
                    findings, inputs.size())).append("\n");

                if (findings.isEmpty()) {
                    sb.append("\n没有发现权重与结论的冲突。\n");
                } else {
                    sb.append("\n发现：\n");
                    for (var f : findings) {
                        sb.append("\n【").append(f.severity()).append("】").append(f.what()).append('\n');
                        if (!f.why().isBlank()) sb.append("  为什么重要：").append(f.why()).append('\n');
                        if (!f.todo().isBlank()) sb.append("  可以做什么：").append(f.todo()).append('\n');
                    }
                }
                if (!valuation.estimatedCodes().isEmpty()) {
                    sb.append("\n注：以下按成本价估算市值 —— ")
                        .append(String.join("、", valuation.estimatedCodes())).append('\n');
                }
                int failed = toReview.size() - inputs.size();
                return ToolResult.counts(sb.toString().trim(), inputs.size(), failed);
            }
        };
    }

    // ── 输出 ────────────────────────────────────────────────

    private String format(AccountContext account, PortfolioRiskService.Report r, int topN,
                          List<String> estimated) {
        var sb = new StringBuilder();
        sb.append("组合风险（账户：").append(account.accountName()).append("）\n");
        sb.append(String.format("总资产 %.0f 元，现金占比 %.1f%%%n",
            r.totalValue(), r.positionPct() * 100));
        sb.append(String.format("集中度：第一大 %.1f%%｜前三合计 %.1f%%｜HHI %.3f%n",
            r.top1Weight() * 100, r.top3Weight() * 100, r.hhi()));

        sb.append("\n持仓权重（前 ").append(Math.min(topN, r.weights().size())).append("）：\n");
        r.weights().stream().limit(Math.max(1, topN)).forEach(e ->
            sb.append(String.format("  %s  %.1f%%%n", e.getKey(), e.getValue() * 100)));

        sb.append("\n行业暴露：\n");
        r.sectors().forEach(e ->
            sb.append(String.format("  %s  %.1f%%%n", e.getKey(), e.getValue() * 100)));

        if (!r.correlations().isEmpty()) {
            sb.append("\n相关性（日收益，样本 ≥")
                .append(PortfolioRiskService.MIN_RETURNS).append("）：\n");
            r.correlations().entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(5)
                .forEach(e -> sb.append(String.format("  %s  %.2f%n", e.getKey(), e.getValue())));
        } else {
            sb.append("\n相关性：历史样本不足，暂不给出（不给噪声比给一个看起来精确的数更好）\n");
        }

        if (r.maxDrawdown() != null) {
            sb.append(String.format("%n历史最大回撤（按当前权重近似）：%.1f%%%n", r.maxDrawdown() * 100));
        }

        if (!r.warnings().isEmpty()) {
            sb.append("\n⚠ 需要注意：\n");
            r.warnings().forEach(w -> sb.append("  - ").append(w).append('\n'));
        } else {
            sb.append("\n没有触发集中度/相关性警戒线。\n");
        }

        if (!estimated.isEmpty()) {
            sb.append("\n注：以下持仓取不到实时行情，按成本价估算市值 —— ")
                .append(String.join("、", estimated)).append('\n');
        }
        sb.append("\n如需深挖单只票，用 deep_diagnosis；多持仓逐票体检用 holding_review。");
        return sb.toString();
    }
}
