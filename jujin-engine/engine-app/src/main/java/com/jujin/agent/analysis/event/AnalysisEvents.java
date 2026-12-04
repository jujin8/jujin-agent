package com.jujin.agent.analysis.event;

import java.time.LocalDate;

/**
 * 评分/预计算域事件 — 发布到 Freeway EventBus，
 * 替换"静态 isRunning 标志 + 轮询"的跨组件协调（SSE / WebHook / 消费方订阅）。
 *
 * <p>发布点: {@code AnalysisBatchRunHandlers} / {@code AnalysisPrecomputeHandlers}
 * （批量评分、因子/技术指标预计算完成后）。
 */
public sealed interface AnalysisEvents {

    /** 批量评分完成（BatchScoringService.run 返回后）。 */
    record BatchScoresReady(LocalDate date, int totalScored, int topCount) implements AnalysisEvents {}

    /** 批量评分状态变化（running 切换）。由 ProgressEventsPublisher 节流发布。 */
    record BatchStatusChanged(boolean running, String status, int totalScored) implements AnalysisEvents {}

    /** 因子/技术指标预计算完成。 */
    record PrecomputeCompleted(LocalDate from, LocalDate to, String kind) implements AnalysisEvents {}

    /** 预计算失败。 */
    record PrecomputeFailed(LocalDate from, LocalDate to, String kind, String error) implements AnalysisEvents {}

    /** 预计算进度（节流发布 — 由 ProgressEventsPublisher 每 2s 采样 PrecomputeGlobals）。 */
    record PrecomputeProgress(String kind, int done, int total) implements AnalysisEvents {}
}
