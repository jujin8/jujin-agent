package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.data.*;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.freeway.commons.json.JsonObject;
import java.util.List;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ETF 期权分析器。
 *
 * <p>消费 SinaOptionClient（合约清单/T型报价/希腊字母+IV），
 * 分析期权隐含波动率、持仓结构、多空力量对比，判断市场预期和风险偏好。
 *
 * <p>适用于 ETF 期权标的（510050/510300/588000/510500）的诊断。
 */
public final class AnalystOptions extends AnalystBase {

    public static final String ROLE = "role_options";
    public static final String LABEL = "期权";

    private final SinaOptionClient optionClient;
    private final TencentQuoteClient quoteClient;

    @Inject
    public AnalystOptions(LlmClient fastLlm, DiagnosisMemory memory,
                          SinaOptionClient optionClient, TencentQuoteClient quoteClient) {
        super(fastLlm, memory);
        this.optionClient = optionClient;
        this.quoteClient = quoteClient;
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "期权分析仅适用A股ETF期权市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() { return List.of(); }

    @Override
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var context = new StringBuilder(anchor(name, code));

        // 判断是否是ETF期权标的
        String underlying = mapToOptionUnderlying(code);
        if (underlying == null) {
            context.append("当前标的" + code + "不是ETF期权标的（支持: 510050/510300/588000/510500），跳过期权分析。\n");
            return context.toString();
        }

        context.append("ETF期权标的管理: ").append(optionName(underlying)).append("(")
               .append(underlying).append(")\n\n");

        // 1. ETF 实时行情
        try {
            var quote = quoteClient.fetchOne(StockIdentity.of(underlying, Market.CN));
            if (quote != null && quote.curPrice() != null) {
                context.append("=== ETF 实时行情 ===\n")
                    .append(quote.name()).append(" ").append(quote.curPrice()).append("元")
                    .append(" PE:").append(quote.pe() != null ? quote.pe().toString() : "N/A")
                    .append(" PB:").append(quote.pb() != null ? quote.pb().toString() : "N/A")
                    .append("\n\n");
            }
        } catch (Exception e) {
            context.append("ETF 行情暂不可用\n\n");
        }

        // 2. 期权合约清单
        try {
            var calls = optionClient.fetchContractCodes(underlying, true);
            var puts = optionClient.fetchContractCodes(underlying, false);
            if (!calls.isEmpty() || !puts.isEmpty()) {
                context.append("=== 期权合约清单 ===\n");
                context.append("认购合约月份: ");
                calls.keySet().forEach(m -> context.append(m).append(" "));
                context.append("\n认沽合约月份: ");
                puts.keySet().forEach(m -> context.append(m).append(" "));
                context.append("\n\n");
            }
        } catch (Exception e) {
            context.append("期权合约数据暂不可用\n\n");
        }

        // 3. 近月平值期权 T型报价 + 希腊字母
        try {
            var calls = optionClient.fetchContractCodes(underlying, true);
            if (!calls.isEmpty()) {
                String nearMonth = calls.keySet().iterator().next();
                List<String> codes = calls.get(nearMonth);
                if (!codes.isEmpty()) {
                    // 近月平值附近（中间档）
                    String atmCode = codes.get(codes.size() / 2);

                    context.append("=== 近月平值认购期权 ===\n");
                    var tq = optionClient.fetchTQuote(atmCode);
                    if (tq != null) {
                        context.append(SinaOptionClient.formatTQuote(tq));
                        context.append("\n");
                    }
                    var gr = optionClient.fetchGreeks(atmCode);
                    if (gr != null) {
                        context.append(SinaOptionClient.formatGreeks(gr)).append("\n");
                    }
                    context.append("\n");
                }
            }
        } catch (Exception e) {
            context.append("期权T型报价数据暂不可用\n\n");
        }

        // 4. 近月平值认沽期权
        try {
            var puts = optionClient.fetchContractCodes(underlying, false);
            if (!puts.isEmpty()) {
                String nearMonth = puts.keySet().iterator().next();
                List<String> codes = puts.get(nearMonth);
                if (!codes.isEmpty()) {
                    String atmCode = codes.get(codes.size() / 2);
                    context.append("=== 近月平值认沽期权 ===\n");
                    var tq = optionClient.fetchTQuote(atmCode);
                    if (tq != null) {
                        context.append(SinaOptionClient.formatTQuote(tq)).append("\n");
                    }
                    var gr = optionClient.fetchGreeks(atmCode);
                    if (gr != null) {
                        context.append(SinaOptionClient.formatGreeks(gr)).append("\n");
                    }
                    context.append("\n");
                }
            }
        } catch (Exception e) {
            context.append("认沽期权数据暂不可用\n\n");
        }

        context.append("[你的任务：从期权角度分析，关注隐含波动率变化、认购/认沽成交持仓比、"
            + "IV 期限结构、多空力量对比。结合标的ETF行情，判断市场预期和风险偏好。"
            + "高IV+高Put持仓=避险情绪，低IV+高Call持仓=乐观预期。]\n");

        return context.toString();
    }

    @Override
    protected String prompt(Market m) {
        return """
        You are an ETF options analyst for A-shares (50ETF/300ETF/科创50ETF/500ETF).
        The provided data includes ETF underlying quotes, options contract list,
        T-quotes (bid/ask/last/open interest), and Greeks (Delta/Gamma/Theta/Vega) + IV.

        Your analysis should focus on:
        - Implied volatility level: is IV elevated (fear) or depressed (complacency)?
          Compare to historical IV range.
        - Put/Call ratio: by volume and open interest — are traders hedging or speculating?
        - Skew structure: are out-of-the-money puts expensive relative to calls?
          (steep put skew = downside fear)
        - Term structure: is near-term IV higher than远期 (backwardation = near-term fear)
          or lower (contango = normal)?
        - Greeks positioning: large gamma exposure suggests market-maker hedging pressure;
          large theta decay benefits option sellers
        - Combine with underlying ETF price/PE/PB to assess whether option market
          pricing is consistent with fundamentals

        Output as JSON: {"llm_role":"role_options","llm_sentiment":"bullish|neutral|bearish",
        "llm_confidence":<0-100>,
        "llm_summary":"<3-5 sentence analysis in Chinese>",
        "ivLevel":"偏高|正常|偏低|数据不足",
        "putCallRatio":"偏高(避险)|正常|偏低(乐观)|数据不足",
        "optionSentiment":"避险|中性|乐观|无法判断",
        "keyLevel":"<key strike price with highest open interest>"}
        """;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "期权分析暂不可用"; }

    // ── helpers ────────────────────────────────────

    private static String mapToOptionUnderlying(String code) {
        if (code == null) return null;
        return switch (code) {
            case "510050", "510300", "588000", "510500" -> code;
            default -> null;
        };
    }

    private static String optionName(String code) {
        return switch (code) {
            case "510050" -> "上证50ETF";
            case "510300" -> "沪深300ETF";
            case "588000" -> "科创50ETF";
            case "510500" -> "中证500ETF";
            default -> code;
        };
    }
}
