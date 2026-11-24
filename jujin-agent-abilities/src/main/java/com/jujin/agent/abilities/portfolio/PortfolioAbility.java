package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.quant.risk.PortfolioRiskService;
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

    private final PortfolioPort portfolio;
    private final TencentQuoteClient quotes;
    private final StockInfoIndex index;
    private final KlineReadPort klines;
    private final com.jujin.agent.assess.engine.DiagnosisPort diagnosis;

    @Inject
    public PortfolioAbility(PortfolioPort portfolio, TencentQuoteClient quotes,
                            StockInfoIndex index, KlineReadPort klines,
                            com.jujin.agent.assess.engine.DiagnosisPort diagnosis) {
        this.portfolio = portfolio;
        this.quotes = quotes;
        this.index = index;
        this.klines = klines;
        this.diagnosis = diagnosis;
    }

    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "portfolio"; }
    @Override public String name() { return "组合管理"; }
    @Override public String description() { return "组合风险画像与持仓体检"; }
    @Override public String whenToUse() { return "用户问「我的整体风险/是不是押在一个方向」时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var a = com.jujin.agent.abilities.support.AbilityContexts.accountOf(ctx);
        var m = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return java.util.List.of(portfolioRisk(a, m), holdingReview(a, m),
            listHoldings(a, m), recordTrade(a, m));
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
        var estimated = new ArrayList<String>();
        double holdingsValue = 0;
        sb.append("\n持仓：\n");
        for (var h : state.holdings()) {
            double price = priceOf(h.code(), h.costBasis(), market, estimated);
            double marketValue = price * h.shares();
            holdingsValue += marketValue;
            double pnl = (price - h.costBasis().doubleValue()) * h.shares();
            sb.append("- ").append(h.code()).append(" ").append(h.name())
                .append("｜").append(h.shares()).append(" 股")
                .append("｜成本 ").append(h.costBasis().stripTrailingZeros().toPlainString())
                .append("｜最新 ").append(String.format(java.util.Locale.ROOT, "%.2f", price))
                .append("｜市值 ").append(String.format(java.util.Locale.ROOT, "%.2f", marketValue))
                .append("｜浮盈亏 ").append(String.format(java.util.Locale.ROOT, "%+.2f", pnl))
                .append('\n');
        }
        double total = state.cash().doubleValue() + holdingsValue;
        sb.append("总资产（现金+按现价持仓）：").append(String.format(java.util.Locale.ROOT, "%.2f", total)).append(" 元");
        if (!estimated.isEmpty()) {
            sb.append("\n⚠ 行情不可用、按成本价估算的持仓：").append(String.join(", ", estimated));
        }
        return ToolResult.ok(sb.toString());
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
        PortfolioPort.Side side;
        try {
            side = PortfolioPort.Side.valueOf(String.valueOf(args.get("side")).strip().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return ToolResult.failed("side 必须是 BUY 或 SELL。");
        }
        if (!(args.get("shares") instanceof Number n) || n.intValue() <= 0) {
            return ToolResult.failed("shares 必须是正整数。");
        }
        int shares = ((Number) args.get("shares")).intValue();
        BigDecimal price = decimal(args.get("price"));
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
                var q = quotes.fetchOne(StockIdentity.of(code, m));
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
                .filter(h -> h.code().equals(code)).mapToInt(PortfolioService.Holding::shares).sum();
            var sb = new StringBuilder("已记账（虚拟组合，不接券商）：\n");
            sb.append(side == PortfolioPort.Side.BUY ? "买入 " : "卖出 ")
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
            .mapToInt(PortfolioService.Holding::shares).sum();
    }

    private static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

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
                    + "这是组合视角；单只票的深挖请用 diagnose。";
            }
            @Override public String whenToUse() { return "用户问「我这几只票风险大吗/是不是押在一个方向」"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.REALTIME;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "topN", Map.of("type", "integer",
                        "description", "只报前 N 大持仓的明细（可选，默认 10）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                int topN = args.get("topN") instanceof Number n ? n.intValue() : 10;

                var state = portfolio.state(account.accountId());
                if (state.holdings().isEmpty()) {
                    return "当前账户（" + account.accountName() + "）没有持仓，组合风险无从谈起。"
                        + "现金 " + state.cash().setScale(0, java.math.RoundingMode.HALF_UP) + " 元。";
                }

                var positions = new ArrayList<PortfolioRiskService.Position>();
                var estimated = new ArrayList<String>();
                var priceSeries = new LinkedHashMap<String, List<Double>>();

                for (var h : state.holdings()) {
                    double price = priceOf(h.code(), h.costBasis(), market, estimated);
                    double marketValue = price * h.shares();
                    positions.add(new PortfolioRiskService.Position(
                        h.code(), h.name(), marketValue, industryOf(h.code(), market)));
                    var closes = closesOf(h.code(), market);
                    if (closes.size() >= PortfolioRiskService.MIN_RETURNS + 1) {
                        priceSeries.put(h.code(), closes);
                    }
                }

                var base = PortfolioRiskService.analyze(positions, state.cash().doubleValue());
                var weights = new LinkedHashMap<String, Double>();
                base.weights().forEach(e -> weights.put(e.getKey(), e.getValue()));
                var report = PortfolioRiskService.withMarketStats(base, priceSeries, weights);

                return format(account, report, topN, estimated);
            }
        };
    }

    // ── 取数 ────────────────────────────────────────────────

    /** 现价；取不到则用成本价并记入估算清单。 */
    private double priceOf(String code, BigDecimal costBasis, Market market, List<String> estimated) {
        try {
            var q = quotes.fetchOne(StockIdentity.of(code, market));
            if (q != null && q.curPrice() != null && q.curPrice().signum() > 0) {
                return q.curPrice().doubleValue();
            }
        } catch (Exception e) {
            LOG.debug("取行情失败 {}: {}", code, e.getMessage());
        }
        estimated.add(code);
        return costBasis == null ? 0 : costBasis.doubleValue();
    }

    private String industryOf(String code, Market market) {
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
            LocalDate to = LocalDate.now();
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
                    "topN", Map.of("type", "integer",
                        "description", "体检前 N 大持仓（可选，默认 3，上限 " + MAX_REVIEW + "）"),
                    "style", Map.of("type", "string",
                        "description", "投资风格覆盖（可选，如 value/momentum）")));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                int topN = args.get("topN") instanceof Number n ? n.intValue() : 3;
                topN = Math.max(1, Math.min(topN, MAX_REVIEW));
                String style = args.get("style") == null ? null : String.valueOf(args.get("style")).trim();

                var state = portfolio.state(account.accountId());
                if (state.holdings().isEmpty()) {
                    return ToolResult.ok("当前账户（" + account.accountName() + "）没有持仓，无需体检。");
                }

                // 先按现价算权重（与 portfolio_risk 同一口径）
                var priced = new ArrayList<Map.Entry<com.jujin.agent.abilities.portfolio.PortfolioService.Holding, Double>>();
                var estimated = new ArrayList<String>();
                double holdingsValue = 0;
                for (var h : state.holdings()) {
                    double px = priceOf(h.code(), h.costBasis(), market, estimated);
                    double mv = px * h.shares();
                    holdingsValue += mv;
                    priced.add(Map.entry(h, mv));
                }
                double total = holdingsValue + Math.max(state.cash().doubleValue(), 0);
                priced.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

                var toReview = priced.stream().limit(topN).toList();
                var inputs = new ArrayList<com.jujin.agent.quant.risk.HoldingReview.Holding>();
                var sb = new StringBuilder();
                sb.append("持仓体检（账户：").append(account.accountName())
                    .append("，逐票 light 诊断 + 权重交叉比对）\n");
                sb.append("共 ").append(state.holdings().size()).append(" 只持仓，本次体检前 ")
                    .append(toReview.size()).append(" 大。\n");

                for (var e : toReview) {
                    var h = e.getKey();
                    double weight = total > 0 ? e.getValue() / total : 0;
                    try {
                        // 体检逐票只看结论，进度按"票"汇报（不是按 DAG 节点）
                        var r = diagnosis.light(account.accountId(), h.code(), market, style, null);
                        inputs.add(new com.jujin.agent.quant.risk.HoldingReview.Holding(
                            h.code(), h.name(), weight,
                            r == null || r.decision() == null ? null : r.decision().name(),
                            r == null || r.confidence() == null ? null : r.confidence().doubleValue(),
                            r == null || r.position() == null ? null : r.position().doubleValue()));
                        sb.append(String.format("  · %s 权重 %.1f%% → %s%n", h.code(), weight * 100,
                            r == null || r.decision() == null ? "诊断无结论"
                                : r.decision().name()
                                  + (r.confidence() == null ? "" :
                                     String.format("（置信度 %.0f%%）", r.confidence().doubleValue()))));
                    } catch (Exception ex) {
                        LOG.warn("体检诊断失败 {}: {}", h.code(), ex.getMessage());
                        sb.append("  · ").append(h.code()).append(" 诊断失败（")
                            .append(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage())
                            .append("）—— 该只未参与比对\n");
                    }
                }

                double cashPct = total > 0 ? Math.max(state.cash().doubleValue(), 0) / total : 0;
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
                if (!estimated.isEmpty()) {
                    sb.append("\n注：以下按成本价估算市值 —— ").append(String.join("、", estimated)).append('\n');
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
        sb.append("\n如需深挖单只票，用 diagnose；如需调整，用 portfolio_plan（后续提供）。");
        return sb.toString();
    }
}
