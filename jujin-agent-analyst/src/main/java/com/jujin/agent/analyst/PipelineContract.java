package com.jujin.agent.analyst;

import com.jujin.freeway.flow.Graph;

import java.util.*;

/**
 * 管线数据契约 — 文档化每个 DAG 节点的 FlowContext 读写依赖。
 * 启动时调用 {@link #validate(Graph)} 校验拓扑完整性。
 */
public final class PipelineContract {

    private PipelineContract() {}

    /** 生产者：节点 → 写入 FlowContext 的 KEY。 */
    public static Map<String, Set<String>> produced() {
        var m = new LinkedHashMap<String, Set<String>>();
        m.put("core:collect", Set.of(KEY.NAME, KEY.BARS, KEY.STOCK_IDENTITY, KEY.STOCK_INFO,
            KEY.VOLATILITY_METRICS, KEY.TECHNICAL_SUMMARY, KEY.QUOTE_PE, KEY.QUOTE_PB));
        m.put("analyst:market", Set.of(KEY.summary("market"), KEY.sentiment("market")));
        m.put("analyst:fundamentals", Set.of(KEY.summary("fundamentals"), KEY.sentiment("fundamentals"), KEY.STRUCTURED_FINANCIALS));
        m.put("analyst:sentiment", Set.of(KEY.summary("sentiment"), KEY.sentiment("sentiment")));
        m.put("analyst:news", Set.of(KEY.summary("news"), KEY.sentiment("news")));
        m.put("core:quality_gate", Set.of(KEY.QUALITY_SUMMARY, KEY.QUALITY_FAILURE_COUNT));
        m.put("core:manager", Set.of(KEY.THESIS));
        m.put("core:assumption", Set.of(KEY.ASSUMPTIONS, KEY.ASSUMPTION_RISKS));
        m.put("core:catalyst", Set.of(KEY.CATALYST_EVENTS, KEY.CATALYST_NEAR_TERM_WATCH));
        m.put("core:plan", Set.of(KEY.INVESTMENT_PLAN));
        m.put("core:trader", Set.of(KEY.TRADER_PLAN));
        m.put("core:pm", Set.of(KEY.PM_DECISION, KEY.PM_CONFIDENCE, KEY.PM_REASONING, KEY.PM_POSITION));
        return Collections.unmodifiableMap(m);
    }

    /** 消费者：节点 → 从 FlowContext 读取的 KEY。 */
    public static Map<String, Set<String>> consumed() {
        var m = new LinkedHashMap<String, Set<String>>();
        m.put("core:quality_gate", Set.of(KEY.CODE, KEY.MARKET, KEY.BARS));
        m.put("core:manager", Set.of(
            KEY.summary("market"), KEY.summary("fundamentals"),
            KEY.summary("sentiment"), KEY.summary("news"),
            KEY.TECHNICAL_SUMMARY, KEY.QUOTE_PE, KEY.QUOTE_PB, KEY.STRUCTURED_FINANCIALS));
        m.put("core:assumption", Set.of(KEY.THESIS));
        m.put("core:catalyst", Set.of(KEY.THESIS, KEY.BARS, KEY.CODE));
        m.put("core:plan", Set.of(KEY.QUALITY_SUMMARY, KEY.INVEST_STYLE_CTX, KEY.CODE, KEY.MARKET));
        m.put("core:trader", Set.of(KEY.INVESTMENT_PLAN, KEY.INVEST_STYLE_CTX, KEY.CODE, KEY.MARKET));
        m.put("core:pm", Set.of(KEY.INVESTMENT_PLAN, KEY.TRADER_PLAN, KEY.QUALITY_SUMMARY,
            KEY.INVEST_STYLE_CTX, KEY.CODE, KEY.MARKET));
        return Collections.unmodifiableMap(m);
    }

    /** 校验每个标记的读写 KEY 是否有生产者/消费者。 */
    public static void validate(Set<String> activeMarkers) {
        var prod = produced();
        var cons = consumed();
        var producedKeys = new HashSet<String>();
        for (var keys : prod.values()) producedKeys.addAll(keys);
        // 系统注入 KEY（由 runGraph 写入，非 DAG 节点产出）
        producedKeys.addAll(Set.of(KEY.CODE, KEY.MARKET, KEY.NAME, KEY.LISTENER,
            KEY.MODE, KEY.BACKTEST_DATE, KEY.INVEST_STYLE_CTX, KEY.INVEST_STYLE_ID,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO, KEY.BARS,
            KEY.DATA_SESSION, KEY.DATA_STORE));

        for (var marker : activeMarkers) {
            var reads = cons.getOrDefault(marker, Set.of());
            for (var key : reads) {
                if (!producedKeys.contains(key)) {
                    System.err.printf("[PipelineContract] %s reads '%s' — no producer found%n", marker, key);
                }
            }

            var writes = prod.getOrDefault(marker, Set.of());
            boolean hasConsumer = false;
            for (var entry : cons.entrySet()) {
                for (var k : entry.getValue()) {
                    if (writes.contains(k)) { hasConsumer = true; break; }
                }
                if (hasConsumer) break;
            }
            if (!hasConsumer && !writes.isEmpty()) {
                System.err.printf("[PipelineContract] %s writes %s — no downstream consumer%n", marker, writes);
            }
        }
    }
}
