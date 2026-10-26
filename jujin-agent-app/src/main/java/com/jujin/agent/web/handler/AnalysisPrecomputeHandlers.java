package com.jujin.agent.web.handler;

import com.jujin.agent.analysis.event.AnalysisEvents;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.quant.FactorPrecomputeService;
import com.jujin.agent.quant.PrecomputeGlobals;
import com.jujin.agent.quant.TechPrecomputeService;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.jujin.agent.web.ApiSupport.dateParam;
import static com.jujin.agent.web.ApiSupport.queryParam;

/**
 * Batch 预计算 HTTP handlers — 因子/技术指标预计算与状态查询（原 AnalysisBatchHandlers
 * Precompute 段）。
 */
public final class AnalysisPrecomputeHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisPrecomputeHandlers.class);

    private AnalysisPrecomputeHandlers() {}

    /** GET /api/precompute/readiness — 检查预计算数据就绪状态。 */
    public static final class PrecomputeReadiness implements RouteHandler {
        private final FactorPrecomputeService service;
        public PrecomputeReadiness(@Inject FactorPrecomputeService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var today = LocalDate.now();
                String fromStr = queryParam(ctx, "from", today.minusYears(1).toString());
                String toStr = queryParam(ctx, "to", today.toString());
                var report = service.checkReadiness(dateParam(fromStr, null, "from"), dateParam(toStr, null, "to"));
                var m = new LinkedHashMap<String, Object>();
                m.put("ready", report.ready());
                m.put("issues", report.issues());
                m.put("readyFactors", report.readyFactors());
                m.put("skippedFactors", report.skippedFactors());
                ctx.sendJson(200, m);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/precompute/status — 查看预计算状态（覆盖范围 + 运行进度）。 */
    public static final class PrecomputeStatus implements RouteHandler {
        private final FactorPrecomputeService factorService;
        public PrecomputeStatus(@Inject FactorPrecomputeService factorService) {
            this.factorService = factorService;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var s = factorService.getStatus();
                var p = factorService.getProgress();
                var m = new LinkedHashMap<String, Object>();
                m.put("earliestDate", s.earliestDate() != null ? s.earliestDate().toString() : "无");
                m.put("latestDate", s.latestDate() != null ? s.latestDate().toString() : "无");
                m.put("tradingDays", s.tradingDays());
                m.put("totalFactorRows", s.totalFactorRows());
                m.put("running", p.running());
                m.put("phase", p.phase());
                m.put("totalStocks", p.totalStocks());
                m.put("doneStocks", p.doneStocks());
                m.put("progressPct", p.pct());
                ctx.sendJson(200, m);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** POST /api/precompute/reset — 清空所有预计算数据。 */
    public static final class PrecomputeReset implements RouteHandler {
        private final PrecomputedFactorStore store;
        public PrecomputeReset(@Inject PrecomputedFactorStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                store.truncateAll();
                ctx.sendJson(200, Map.of("status", "truncated"));
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** POST /api/precompute/factor — 只算策略因子。 */
    public static final class PrecomputeFactor implements RouteHandler {
        private final FactorPrecomputeService precomputeService;
        private final EventBus eventBus;
        public PrecomputeFactor(@Inject FactorPrecomputeService precomputeService,
                                @Inject EventBus eventBus) {
            this.precomputeService = precomputeService;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = dateParam(fromStr, null, "from"); var to = dateParam(toStr, null, "to");
                var p = precomputeService.getProgress();
                if (p.running()) { throw new ApiException(409, "预计算正在运行中"); }
                ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
                Thread.ofVirtual().name("precompute-factor").start(() -> {
                    try {
                        precomputeService.precomputeAllStockFactors(from, to);
                        eventBus.publish(new AnalysisEvents.PrecomputeCompleted(from, to, "factor"));
                    } catch (Exception e) {
                        LOG.error("Factor precompute failed", e);
                        eventBus.publish(new AnalysisEvents.PrecomputeFailed(from, to, "factor", e.getMessage()));
                    }
                });
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** POST /api/precompute/tech — 只算技术指标。 */
    public static final class PrecomputeTech implements RouteHandler {
        private final TechPrecomputeService techPrecomputeService;
        private final EventBus eventBus;
        public PrecomputeTech(@Inject TechPrecomputeService techPrecomputeService,
                              @Inject EventBus eventBus) {
            this.techPrecomputeService = techPrecomputeService;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String fromStr = queryParam(ctx, "from", LocalDate.now().minusYears(3).toString());
                String toStr = queryParam(ctx, "to", LocalDate.now().toString());
                var from = dateParam(fromStr, null, "from"); var to = dateParam(toStr, null, "to");
                if (techPrecomputeService.isRunning()) {
                    throw new ApiException(409, "技术指标预计算正在运行中");
                }
                ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
                Thread.ofVirtual().name("precompute-tech").start(() -> {
                    try {
                        techPrecomputeService.precomputeAll(from, to);
                        eventBus.publish(new AnalysisEvents.PrecomputeCompleted(from, to, "tech"));
                    } catch (Exception e) {
                        LOG.error("Tech precompute failed", e);
                        eventBus.publish(new AnalysisEvents.PrecomputeFailed(from, to, "tech", e.getMessage()));
                    }
                });
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** POST /api/precompute/reset/tech — 清空 tech_indicators 表。 */
    public static final class PrecomputeResetTech implements RouteHandler {
        private final PrecomputedFactorStore store;
        public PrecomputeResetTech(@Inject PrecomputedFactorStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                store.truncateTech();
                ctx.sendJson(200, Map.of("status", "tech_truncated"));
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/precompute/tech-status — 技术指标独立进度。 */
    public static final class PrecomputeTechStatus implements RouteHandler {
        @Inject public PrecomputeTechStatus() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var m = new LinkedHashMap<String, Object>();
                var tech = PrecomputeGlobals.step("tech");
                m.put("running", tech.running);
                m.put("progressPct", tech.total > 0 ? tech.done * 100 / tech.total : 0);
                m.put("totalStocks", tech.total);
                m.put("doneStocks", tech.done);
                ctx.sendJson(200, m);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }
}
