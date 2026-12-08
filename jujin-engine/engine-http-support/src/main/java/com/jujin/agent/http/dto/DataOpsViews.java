package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * 数据运维端点的响应 DTO —— 采集 / 覆盖统计 / 新鲜度 / 回填 / 就绪度。
 *
 * <p>这些端点的消费者是运维脚本与数据面板：字段一旦漂移，最坏的结果是**静默地少采一块数据**
 * 而没人发现。所以响应体从 Map 换成 record，改字段必须动这里，契约与类型跟着走。
 *
 * <p>可空口径：`collected/code/scope/...` 属于"按分支给"的字段 —— 采集任务有 5 种分支
 * （单只 / 全市场 / 财报 / 指数 / 自选），一次响应只会填其中一部分，其余为 null。
 */
public final class DataOpsViews {

    private DataOpsViews() {}

    /** `POST /api/data/collect`：按分支填字段。 */
    public record Collect(Integer collected, String code, String scope,
                          Integer watchlist, Integer sectors,
                          /** scope=fundamentals 时的提交只数 */
                          Integer codes,
                          /** scope=fundamentals 时后台执行（202） */
                          Boolean async, String note) {}

    /** `GET /api/data/stats`：某只票的 K 线覆盖与缺口。 */
    public record Stats(String code, long bars, boolean indexPath, int gapTolerance,
                        int gapDays, List<String> gaps, String storePath) {}

    /** `GET /api/data/freshness`：是否有一条"昨天或今天"的 K 线。 */
    public record Freshness(String code, boolean fresh, String latestKLine, String today) {}

    /** `GET/POST /api/data/backfill`：阶段 + 窗口化 K 线进度。 */
    public record Backfill(String status, String startedAt, String completedAt,
                           Map<String, Phase> phases, Boolean running,
                           String floorDate, Integer windowDays,
                           List<KlineWindow> windows, Integer percent) {}

    /** 单个回填阶段。 */
    public record Phase(String status, int completed, int total, List<String> errors) {}

    /** 单个 K 线窗口；`skipped` 是“窗口内无历史”，不是失败。 */
    public record KlineWindow(String start, String end, String status,
                              int completed, int total, int skipped, int failed,
                              String cursor, List<String> errors) {}

    /** `DELETE /api/data/backfill`（停止）。 */
    public record BackfillStop(String status) {}

    // ── 就绪度 ───────────────────────────────────────────────

    /** `GET /api/data/readiness`：全市场五类数据的覆盖与缺口。 */
    public record Readiness(String checkDate, SummaryView summary, Gaps gaps) {}

    /** 聚合统计；`coverage` 在 totalStocks=0 时为空（除零保护，不是 0%）。 */
    public record SummaryView(int totalStocks, int klineHasData, int klineEnough120,
                              int klineEnough20, int klineFresh, int fundHasData,
                              int fundEnoughYoy, int fundEnoughStability, int newsHasData,
                              int newsFresh, int flowHasData, int flowFresh,
                              int sectorHeatReady, int allFiveReady, int allFiveFresh,
                              Map<String, Integer> sectorSnapshots, Coverage coverage) {}

    /** 各类数据覆盖率（百分比，保留 1 位小数）。 */
    public record Coverage(double kline, double klineEnough120, double fundamentals,
                           double news, double fundFlow) {}

    /** 缺口清单：每类最多列 20 条，超出部分以一段说明收尾。 */
    public record Gaps(List<String> noKline, List<String> insufficientBars,
                       List<String> noFundamentals, List<String> noNews,
                       List<String> noFundFlow, Map<String, Integer> gapCounts) {}
}
