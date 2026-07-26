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

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 打板情绪 + 题材热度分析器。
 *
 * <p>消费 DabanClient（涨停四池/情绪温度计）和 HotStocksClient（热点归因），
 * 分析涨停效应、题材热度分布、连板梯队，判断市场短线情绪。
 */
public final class AnalystLimitUp extends AnalystBase {

    public static final String ROLE = "role_limit_up";
    public static final String LABEL = "打板";

    private final DabanClient dabanClient;
    private final HotStocksClient hotStocksClient;

    @Inject
    public AnalystLimitUp(LlmClient fastLlm, DiagnosisMemory memory,
                          DabanClient dabanClient, HotStocksClient hotStocksClient) {
        super(fastLlm, memory);
        this.dabanClient = dabanClient;
        this.hotStocksClient = hotStocksClient;
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "打板/题材热度分析仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() { return List.of(); }

    @Override
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var context = new StringBuilder(anchor(name, code));
        String date = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String dateDash = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);

        // 1. 打板情绪温度计
        try {
            var sent = dabanClient.calcSentiment(date);
            if (sent != null) {
                context.append("=== 打板情绪温度计 ===\n")
                    .append(DabanClient.formatSentiment(sent)).append("\n\n");
            }
        } catch (Exception e) {
            context.append("打板情绪数据暂不可用\n\n");
        }

        // 2. 涨停池 + 涨停原因题材
        try {
            var zt = dabanClient.fetchZTPool(date);
            if (!zt.isEmpty()) {
                context.append(DabanClient.formatZTPool(zt)).append("\n");
                // 连板梯队详情
                var ladder = new java.util.TreeMap<Integer, java.util.List<String>>();
                for (var s : zt) {
                    int days = Math.max(1, s.limitDays());
                    ladder.computeIfAbsent(days, k -> new java.util.ArrayList<>())
                        .add(s.name() + "(" + s.code() + ")");
                }
                context.append("连板梯队详情:\n");
                for (var e : ladder.entrySet())
                    context.append("  ").append(e.getKey()).append("板: ")
                        .append(String.join(", ", e.getValue())).append("\n");
                context.append("\n");
            }
        } catch (Exception e) {
            context.append("涨停池数据暂不可用\n\n");
        }

        // 3. 同花顺涨停原因题材
        try {
            var reasons = dabanClient.fetchThsLimitUp(date);
            if (!reasons.isEmpty()) {
                context.append(DabanClient.formatThsLimitUp(reasons)).append("\n");
                // 按题材统计涨停家数
                var reasonCount = new java.util.LinkedHashMap<String, Integer>();
                for (var r : reasons) {
                    if (r.reason() != null && !r.reason().isBlank()) {
                        reasonCount.merge(r.reason(), 1, Integer::sum);
                    }
                }
                context.append("涨停题材热度排行:\n");
                reasonCount.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(e -> context.append("  ").append(e.getKey())
                        .append(": ").append(e.getValue()).append("只\n"));
                context.append("\n");
            }
        } catch (Exception e) {
            context.append("涨停原因数据暂不可用\n\n");
        }

        // 4. 热点归因 — 题材热度分布
        try {
            var hot = hotStocksClient.fetch(dateDash);
            if (!hot.isEmpty()) {
                context.append(HotStocksClient.format(hot)).append("\n");
                var grouped = hotStocksClient.groupByReason(hot);
                if (!grouped.isEmpty()) {
                    context.append(HotStocksClient.formatByReason(grouped)).append("\n");
                }
            }
        } catch (Exception e) {
            context.append("热点归因数据暂不可用\n\n");
        }

        context.append("[你的任务：从短线打板生态角度分析，关注涨停效应、连板高度、题材热度、"
            + "炸板率/晋级率体现的赚钱效应，判断市场短线情绪阶段。"
            + "将涨停题材与热点归因交叉验证，识别主线题材。]\n");

        return context.toString();
    }

    @Override
    protected String prompt(Market m) {
        return """
        You are a limit-up / short-term sentiment analyst for A-shares.
        The provided data includes limit-up board statistics, sentiment thermometer,
        hot stock reason attribution, and concept/theme heat distribution.

        Your analysis should focus on:
        - Market sentiment phase: is the short-term environment bullish (放量涨停/高连板),
          neutral (分化), or bearish (炸板率高/跌停多)?
        - Main theme identification: which concept themes have the most limit-up stocks?
          Is there a clear main line (主线题材)?
        - Ladder structure: is the highest board count expanding? Are there 5+ board leaders?
          Healthy ladder = 高度板+中位股+首板结构完整
        - Profitability: broken board rate (炸板率), promotion rate (晋级率) — are traders making money?
        - Hot stock reason correlation: cross-validate 东财涨停池 with 同花顺 reason tags
        - Sector rotation signals: which sectors/concepts are seeing concentrated limit-up activity?

        Output as JSON: {"llm_role":"role_limit_up","llm_sentiment":"bullish|neutral|bearish",
        "llm_confidence":<0-100>,
        "llm_summary":"<3-5 sentence analysis in Chinese>",
        "marketSentimentPhase":"主升|分化|退潮|冰点",
        "mainTheme":"<current main trading theme, or '无明显主线'>",
        "maxBoardHeight":<highest consecutive limit-up days>,
        "themeHeatRanking":"<top 3-5 themes sorted by count>"}
        """;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "打板分析暂不可用"; }
}
