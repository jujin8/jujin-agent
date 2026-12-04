package com.jujin.agent.assess.core;

import com.jujin.freeway.commons.json.JsonUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Progress event emitted during the diagnosis DAG execution. */
public record DiagnosisEvent(
    String node,          // node name: "collect", "technical", "sentiment", ...
    String status,        // "start", "done", "error", "result"
    String label,         // human-readable label in Chinese: "技术分析", "基本面", ...
    String message,       // brief status message or error text
    int progress,         // 0-100 estimated progress
    Map<String, String> extra  // optional extra fields (sentiment, summary preview, etc.)
) {
    public static DiagnosisEvent start(String node, String label, int progress) {
        return new DiagnosisEvent(node, "start", label, "", progress, Map.of());
    }

    public static DiagnosisEvent done(String node, String label, int progress,
                                       String sentiment, String summary) {
        return new DiagnosisEvent(node, "done", label, "",
            progress, Map.of("sentiment", sentiment,
                "summary", summary != null ? summary : ""));
    }

    /**
     * **流式增量**：某个节点正在生成正文，这是其中的一小段。
     *
     * <p>与其它 status 的区别：它不是"节点状态"，而是"正文的一段"。前端按顺序拼接即可还原。
     * {@code progress} 沿用该节点自己的进度值，避免进度条被增量事件拉回去。
     *
     * <p>为什么带 node/label：增量可能来自多个节点（经理、将来的 PM），前端要能分清
     * "这段字是谁在说"。
     */
    public static DiagnosisEvent delta(String node, String label, int progress, String text) {
        return new DiagnosisEvent(node, "delta", label, text == null ? "" : text, progress, Map.of());
    }

    public static DiagnosisEvent error(String node, String label, int progress, String err) {
        return new DiagnosisEvent(node, "error", label, err, progress, Map.of());
    }

    public static DiagnosisEvent result(DiagnosisResult r) {
        var m = new LinkedHashMap<String, String>();
        m.put("ticker", r.ticker());
        m.put("tickerName", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence().toString());
        m.put("calibratedConfidence", r.calibratedConfidence().toString());
        m.put("calibrationApplied", String.valueOf(r.calibrationApplied()));
        m.put("calibrationSamples", String.valueOf(r.calibrationSamples()));
        m.put("reasoning", r.reasoning());
        m.put("debateSummary", r.debateSummary() != null ? r.debateSummary() : "");
        m.put("analystReportsJson", analystReportsToJson(r));
        m.put("investmentPlan", r.investmentPlan() != null ? r.investmentPlan() : "");
        m.put("tradingPlan", r.tradingPlan() != null ? r.tradingPlan() : "");
        m.put("riskDebateSummary", r.riskDebateSummary() != null ? r.riskDebateSummary() : "");
        m.put("risk", r.risk() != null ? r.risk() : "");
        m.put("exitPlan", r.exitPlan() != null ? r.exitPlan() : "");
        m.put("stockholdersPlan", r.stockholdersPlan() != null ? r.stockholdersPlan() : "");
        m.put("position", r.position() != null ? r.position().toString() : "0");
        String confidenceText = r.calibrationApplied()
            ? r.calibratedConfidence().intValue() + "% 校准 / 原始 " + r.confidence().intValue() + "%"
            : r.confidence().intValue() + "%";
        return new DiagnosisEvent("", "result", "诊股完成",
            r.decision().name() + " " + r.position().intValue() + "% (" + confidenceText + ")",
            100, Collections.unmodifiableMap(m));
    }

    private static String analystReportsToJson(DiagnosisResult r) {
        var list = new ArrayList<Map<String, Object>>();
        for (var ar : r.analystReports()) {
            // confidence 必须随事件下发——此前缺失导致前端/CLI 从 SSE 拿到的分析师置信度恒 0
            //
            // **null 必须容忍**：agent 模式下 PM 只问它需要的维度，没被问的角色没有摘要
            // （summary = null）。旧实现用 `Map.of(...)` 直接 NPE，整个 result 事件发不出去 ——
            // 前端看到的是"跑完了但没有结果"，而且异常堆栈里只指向 Map.of。
            var m = new LinkedHashMap<String, Object>();
            m.put("role", ar.role());
            m.put("summary", ar.summary() == null ? "" : ar.summary());
            m.put("sentiment", ar.sentiment() == null ? "neutral" : ar.sentiment());
            m.put("confidence", ar.confidence());
            list.add(m);
        }
        return JsonUtils.toJson(list);
    }

    /** Listener invoked as the diagnosis pipeline progresses. */
    @FunctionalInterface
    public interface Listener {
        void onEvent(DiagnosisEvent event);
    }
}
