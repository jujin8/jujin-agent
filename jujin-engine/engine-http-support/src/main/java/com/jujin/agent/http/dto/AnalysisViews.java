package com.jujin.agent.http.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 分析读模型端点的响应 DTO —— 批量诊断、跨股对比、历史与最近结果。
 *
 * <p>这些端点回答的是"**已经发生过什么**"（历史/最近）与"**一批票现在怎样**"
 * （批量/对比），不是单只票的完整诊断（那是 `DiagnosisView`）。
 *
 * <p>空值口径：
 * <ul>
 *   <li>{@code ResultRow} 的 {@code error} 非空表示该票诊断失败，其余数值为 null；</li>
 *   <li>{@code HistoryRow} 的置信度/仓位可为 null（旧记录没有这些字段）；</li>
 *   <li>`_fingerprint` 这类内部字段**不**出现在读模型里 —— 它是缓存键，不是事实。
 * </ul>
 */
public final class AnalysisViews {

    private AnalysisViews() {}

    /** 一票一条的结论摘要（批量诊断与跨股对比共用）。 */
    public record ResultRow(String code, String name, String decision,
                            BigDecimal confidence, BigDecimal calibratedConfidence,
                            Boolean calibrationApplied, BigDecimal position, String error) {}

    /** `GET /api/analysis/batch/{market}`：一次批量诊断的逐票结论。 */
    public record BatchResult(String market, int count, List<ResultRow> results) {}

    /** 一条历史诊断（索引行）。 */
    public record HistoryRow(String code, String name, String date, String decision,
                             Integer confidence, Integer calibratedConfidence,
                             Boolean calibrationApplied, Integer calibrationSamples,
                             Integer position, String reasoning, String investStyle,
                             String timestamp) {}

    /** `GET /api/analysis/{code}/history`：单只票的历史（含口径）。 */
    public record HistoryDetail(String code, String style, int total, List<HistoryRow> history) {}

    /** `GET /api/analysis/latest`：最近一日（含前一日）的诊断结果汇总。 */
    public record LatestResult(int total, int buys, int holds, int sells,
                               List<HistoryRow> results) {}

    /** `POST /api/analysis/batch/status`：每只票今天是否已诊断。 */
    public record BatchStatus(String style, Map<String, Boolean> status) {}

    /** `GET /api/compare`：多只票的同一口径判断。 */
    public record Compare(List<ResultRow> stocks) {}

    /**
     * 账本索引行 → 读模型。
     *
     * <p>索引行里还有完整结果字段（分析师报告、计划等）与 `_fingerprint`；
     * 列表端点只暴露"是什么时候、哪只票、什么结论"这一层，完整内容走单票诊断。
     */
    public static HistoryRow historyRow(Map<String, Object> m) {
        return new HistoryRow(
            str(m.get("code")), str(m.get("name")), str(m.get("date")), str(m.get("decision")),
            integer(m.get("confidence")), integer(m.get("calibratedConfidence")),
            m.get("calibrationApplied") instanceof Boolean b ? b : null,
            integer(m.get("calibrationSamples")), integer(m.get("position")),
            str(m.get("reasoning")), str(m.get("investStyle")), str(m.get("timestamp")));
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Integer.parseInt(s.strip()); } catch (NumberFormatException ignored) { }
        }
        return null;
    }
}
