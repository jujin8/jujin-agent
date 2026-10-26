package com.jujin.agent.web.handler;

import com.jujin.agent.quant.BatchScoringService;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * Batch 评分编排 HTTP handlers — 评分任务触发/状态/取消（原 AnalysisBatchHandlers 评分段）。
 */
public final class AnalysisBatchRunHandlers {

    private AnalysisBatchRunHandlers() {}

    /** POST /api/batch/run — 触发一次全量评分。 */
    public static final class BatchRun implements RouteHandler {
        private final BatchScoringService service;
        private final EventBus eventBus;
        public BatchRun(@Inject BatchScoringService service,
                        @Inject EventBus eventBus) {
            this.service = service;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                if (service.isRunning()) {
                    throw new ApiException(409, "批量评分正在运行，请稍后再试");
                }
                var result = service.run();
                // 批量评分完成事件 → SSE/WebHook（替代消费方轮询/静态标志）
                eventBus.publish(new com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady(
                    result.date(), result.totalScored(), result.topCount()));
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/batch/status — 查看运行状态。 */
    public static final class BatchStatus implements RouteHandler {
        private final BatchScoringService service;
        public BatchStatus(@Inject BatchScoringService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var status = service.getLastStatus();
                var m = status.toJson();
                m.put("running", service.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** DELETE /api/batch — 取消运行中的评分。 */
    public static final class BatchStop implements RouteHandler {
        private final BatchScoringService service;
        public BatchStop(@Inject BatchScoringService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            service.cancel();
            ctx.sendJson(200, Map.of("status", "cancelling"));
        }
    }
}
