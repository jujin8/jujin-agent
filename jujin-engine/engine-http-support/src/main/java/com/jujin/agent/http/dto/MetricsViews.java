package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * 指标端点的响应 DTO —— `/api/metrics` 与五条子指标共用一套记录。
 *
 * <p>为什么全部做成 record：这些端点的形状**稳定、被监控面板直接消费**，此前用
 * {@code Map<String,Object>} 拼，字段改名/类型漂移只能靠人眼。记录类是唯一构造点，
 * 改字段必须改这里，契约（{@code docs/openapi.json}）与前端生成类型跟着一起动。
 *
 * <p>空值口径：{@code -1} 表示"没有数据"（不是 0），{@code null} 表示"这次没有这一项"
 * —— 两者含义不同，不要互相替代。
 */
public final class MetricsViews {

    private MetricsViews() {}

    // ── GET /api/metrics ────────────────────────────────────

    public record SystemReport(String uptime, String startTime, CacheSection cache,
                               Map<String, Latency> adapters, DiagnosisSection diagnosis,
                               CostSection llm, CollectionSection dataCollection) {}

    public record CacheSection(double hitRate, long totalHits, long totalMisses,
                               Map<String, CacheStats> byType) {}

    public record CacheStats(long hits, long misses, double hitRate) {}

    /** 单个数据适配器的延迟统计（毫秒）。 */
    public record Latency(long count, long avgMs, long minMs, long maxMs) {}

    public record DiagnosisSection(long total, long success, long failed, double successRate,
                                   long lastDurationMs) {}

    /** estimatedCost 没有进程级计价源时固定为 "-"（未知，不冒充 $0.00）。 */
    public record CostSection(long tokensUsed, String estimatedCost) {}

    /** 最近一次数据采集；从未采过时为 null。 */
    public record CollectionSection(String lastTime, long stockCount, long durationMs) {}

    // ── GET /api/metrics/llm ────────────────────────────────

    public record LlmReport(long requests, long promptTokens, long completionTokens,
                            long cacheCreationTokens, long cacheHitTokens, long cacheMissTokens,
                            long serverToolCalls,
                            /** -1 = provider 未上报缓存字段（不是 0 命中）。 */
                            double cacheHitRate,
                            long firstTokenSamples,
                            /** -1 = 还没有流式样本。 */
                            double avgFirstTokenMs, long maxFirstTokenMs,
                            Map<String, Long> byModel, Map<String, RoleUsage> byRole,
                            List<String> note) {}

    /** 按节点（角色）归属的用量。 */
    public record RoleUsage(long requests, long promptTokens, double cacheHitRate,
                            double avgFirstTokenMs) {}

    // ── GET /api/metrics/debate ─────────────────────────────

    public record DebateReport(long rounds, double avgBullBearSim, double avgRoundDriftSim,
                               SimDrift debate, SimDrift risk, List<DebateRow> detail,
                               List<String> note) {}

    /** 相似度/漂移的一对指标。 */
    public record SimDrift(double sim, double drift) {}

    public record DebateRow(String code, int round, double bullBearSim, double roundDriftSim,
                            String kind) {}

    // ── GET /api/metrics/invalidation ───────────────────────

    public record InvalidationReport(long conditions, List<KindCount> byKind, long automatable,
                                     /** -1 = 还没有样本（不是 0%）。 */
                                     double automatableRatio, boolean sampleSufficient,
                                     List<String> note) {}

    public record KindCount(String kind, long n, boolean automatable) {}

    // ── GET /api/metrics/channels ───────────────────────────

    public record ChannelsReport(Map<String, ChannelPolicy> policies,
                                 List<ChannelObserved> observed, boolean blocked) {}

    public record ChannelPolicy(String channel, double ratePerSecond, long timeoutSeconds,
                                int maxAttempts, long backoffMs) {}

    public record ChannelObserved(String host,
                                  /** -1 = 未配规则（用默认 50 req/s）。 */
                                  double ratePerSecond, long requests, long status429,
                                  long status403, long errors, long avgMillis) {}

    // ── GET /api/metrics/tool-freshness ─────────────────────

    public record ToolFreshnessReport(String checkedAt, String accountId,
                                      FreshnessSummary summary, List<SessionFreshness> sessions) {}

    public record FreshnessSummary(int sessions, int healthy, int warning, int critical,
                                   int staleEvidence, int staleRealtime, int alerts,
                                   /** 从没有过告警时为空。 */
                                   Long lastAlertAt) {}

    public record SessionFreshness(String sessionId, String title, String status,
                                   int staleEvidence, int staleRealtime, int alerts,
                                   Long lastAlertAt, Long lastAlertAgeMs,
                                   List<StaleEntry> staleEntries) {}

    public record StaleEntry(String evidenceId, String tool, String freshness, String ttl,
                             long ageSeconds, String state) {}
}
