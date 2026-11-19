package com.jujin.agent.web.dto;

import java.util.List;
import java.util.Map;

/**
 * 监控与运维端点的响应 DTO —— 健康检查、数据源、进度、自检。
 *
 * <p>这一组回答的是"系统现在能不能用"：LLM 通不通、数据源探到没有、预计算跑到哪、
 * 策略插件有没有被禁用。此前都是 `Map<String,Object>` 拼的，字段名只活在 handler 里，
 * 前端与契约各猜一份。
 *
 * <p>两个刻意的例外：
 * <ul>
 *   <li>{@code HealthAll} 保留 {@code kline_store}/{@code news_cn} 这两个下划线键 ——
 *       它们是既有对外形状，改名属于破坏性变更，不在 DTO 化里顺手做；</li>
 *   <li>{@code Pulse.quote}/{@code lastDiagnosis} 是数据源原始载荷与账本行，形状随来源变，
 *       仍是自由对象。</li>
 * </ul>
 */
public final class MonitorViews {

    private MonitorViews() {}

    // ── 健康检查 ────────────────────────────────────────────

    /** `GET /api/analysis/health`：模型可用性 + 探测时间。 */
    public record AnalysisHealth(String analysis, String llm, String llmStatus,
                                 String checkedAt, Long latencyMs, Integer httpStatus,
                                 String markets) {}

    /** `GET /api/health/all`：进程 + 本地存储 + 新闻缓存的粗检。 */
    public record HealthAll(String server, String kline_store, String news_cn) {}

    /** `GET /api/analysis/stats`：账户维度的小统计。 */
    public record Stats(int memoryEntries, String markets) {}

    // ── 数据源 ──────────────────────────────────────────────

    /**
     * `GET /api/datafeed`：市场列表 + 每个数据主题的可用性 + 每个适配器的注册情况。
     *
     * <p>原先 `?detail=adapters` 返回的是**另一种形状**；现在两种信息合并成一份，
     * 客户端不用再根据参数猜响应体。
     */
    public record DataFeedInfo(List<String> markets, int adapterCount,
                               Map<String, TopicHealth> topics,
                               Map<String, AdapterHealth> adapters) {}

    /** 一个数据主题：没注册 / 注册但不可用（带原因）。 */
    public record TopicHealth(Boolean registered, Boolean available, String error) {}

    /** 一个适配器：启用状态、覆盖的主题与市场、失败计数。 */
    public record AdapterHealth(Boolean enabled, List<String> topics, List<String> markets,
                                int failures, String lastFailure) {}

    // ── 自检 / 进度 ─────────────────────────────────────────

    /** `GET /api/strategy/health?mode=quick|full`：策略插件自检结果按 id 索引。 */
    public record StrategyHealthView(String mode, List<String> disabled,
                                     Map<String, StrategyCheck> strategies) {}

    /** 单个策略自检：ok=false 即被禁用（静态错误），ok=true 仍可能有 warning。 */
    public record StrategyCheck(boolean ok, String status, List<String> warnings,
                                List<String> errors) {}

    /** `GET /api/precompute/status`：因子库覆盖范围 + 运行进度。 */
    public record PrecomputeStatus(String earliestDate, String latestDate, int tradingDays,
                                   long totalFactorRows, boolean running, String phase,
                                   int totalStocks, int doneStocks, int progressPct) {}

    /** `GET /api/precompute/readiness`：预计算前置数据是否够（因子名 → 是否就绪/被跳过）。 */
    public record PrecomputeReadiness(boolean ready, List<String> issues,
                                      Map<String, Boolean> readyFactors,
                                      Map<String, Boolean> skippedFactors) {}

    /** `GET /api/precompute/tech-status`：技术指标独立进度。 */
    public record PrecomputeTechStatus(boolean running, int progressPct,
                                       int totalStocks, int doneStocks) {}

    // ── 盯盘 ────────────────────────────────────────────────

    /**
     * `GET /api/watch`：事件盯盘状态（最近事件 20 条 + 最近复核 5 条）。
     */
    public record Watch(String sessionId, int pending, boolean running, int reviewsToday,
                        int maxReviewsPerDay, String lastReviewAt,
                        List<WatchEvent> events, List<WatchReview> reviews) {}

    /** 一条盯盘事件；`facts` 是事件携带的标量集合（键随事件种类变）。 */
    public record WatchEvent(String eventId, String kind, String code, String name,
                             String market, String source, String observedAt,
                             String summary, Map<String, Object> facts) {}

    /** 一次盯盘复核；`turnId` 为空表示没有起 agent 回合。 */
    public record WatchReview(List<String> eventIds, boolean ok, String text, String error,
                              String turnId, long startedAt, long finishedAt, String reviewedAt) {}

    /**
     * `GET /api/pulse/{code}`：行情原文 + 最近一次诊断。
     *
     * <p>`quote` 是数据源给出的**格式化文本**（DataItem.content），不是结构化行情；
     * `lastDiagnosis` 是账本索引行（与诊断历史同一形状）。
     */
    public record Pulse(String code, String market, String quote,
                        AnalysisViews.HistoryRow lastDiagnosis) {}
}
