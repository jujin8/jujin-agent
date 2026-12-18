package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.analysis.event.AnalysisEvents;
import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.quant.factor.PrecomputeGlobals;
import com.jujin.agent.quant.factor.TechPrecomputeService;
import com.jujin.agent.http.support.ApiException;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Map;

import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import com.jujin.agent.quant.factor.Factor;

/**
 * Batch 预计算 HTTP handlers — 因子/技术指标预计算与状态查询（原 AnalysisBatchHandlers
 * Precompute 段）。
 *
 * <p>异常不在这里接：业务校验抛 {@link ApiException}，其余交给全局 ErrorMapper
 * （记日志 + 500）。此前每个 handle 都包一层 {@code catch (Exception e) { ApiSupport.fail(...) }}，
 * 那层与 ErrorMapper 做的事完全相同，纯冗余。
 */
public final class AnalysisPrecomputeHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisPrecomputeHandlers.class);

    private AnalysisPrecomputeHandlers() {}

    /** GET /api/precompute/readiness — 检查预计算数据就绪状态。 */
    public static final class PrecomputeReadiness implements RouteHandler {
        private final FactorPrecomputeService service;
        public PrecomputeReadiness(@Inject FactorPrecomputeService service) { this.service = service; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var today = MarketTime.today();
            String fromStr = queryParam(ctx, "from", today.minusYears(1).toString());
            String toStr = queryParam(ctx, "to", today.toString());
            var report = service.checkReadiness(dateParam(fromStr, null, "from"), dateParam(toStr, null, "to"));
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.PrecomputeReadiness(
                report.ready(), report.issues(),
                report.readyFactors(), report.skippedFactors()));
        }
    }

    /** GET /api/precompute/status — 查看预计算状态（覆盖范围 + 运行进度）。 */
    public static final class PrecomputeStatus implements RouteHandler {
        private final FactorPrecomputeService factorService;
        public PrecomputeStatus(@Inject FactorPrecomputeService factorService) {
            this.factorService = factorService;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var s = factorService.getStatus();
            var p = factorService.getProgress();
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.PrecomputeStatus(
                s.earliestDate() != null ? s.earliestDate().toString() : "无",
                s.latestDate() != null ? s.latestDate().toString() : "无",
                s.tradingDays(), s.totalFactorRows(),
                p.running(), p.phase(), p.totalStocks(), p.doneStocks(), p.pct()));
        }
    }

    /** POST /api/precompute/reset — 清空所有预计算数据。 */
    public static final class PrecomputeReset implements RouteHandler {
        private final com.jujin.agent.storage.port.FactorMaintenancePort store;
        public PrecomputeReset(@Inject com.jujin.agent.storage.port.FactorMaintenancePort store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (FactorPrecomputeService.isRunning() || PrecomputeGlobals.step("tech").running) {
                throw new ApiException(409, "预计算正在运行中，不能清空预计算数据");
            }
            store.truncateAll();
            ctx.sendJson(200, Map.of("status", "truncated"));
        }
    }

    /**
     * POST /api/precompute/factor — 重建预计算数据：市场上下文 → 策略因子 → 技术指标。
     *
     * <p>路径名保留 {@code factor}（客户端契约），但**三步都跑**。此前这里只调
     * {@code precomputeAllStockFactors}，于是"重建因子库"之后 {@code tech_indicators}
     * 会长期为空，而 MACD/RSI/BOLL 四个因子按 NEUTRAL(50) 静默参与评分
     * （2026-11-09 在真实数据上实测到：因子表 1172 天，技术指标 0 行）。
     * 独立的 tech 端点仍在（{@code /api/precompute/tech}），用于只补技术指标。
     */
    public static final class PrecomputeFactor implements RouteHandler {
        private final FactorPrecomputeService precomputeService;
        private final EventBus eventBus;
        public PrecomputeFactor(@Inject FactorPrecomputeService precomputeService,
                                @Inject EventBus eventBus) {
            this.precomputeService = precomputeService;
            this.eventBus = eventBus;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String fromStr = queryParam(ctx, "from", MarketTime.today().minusYears(3).toString());
            String toStr = queryParam(ctx, "to", MarketTime.today().toString());
            var from = dateParam(fromStr, null, "from"); var to = dateParam(toStr, null, "to");
            var p = precomputeService.getProgress();
            if (p.running()) { throw new ApiException(409, "预计算正在运行中"); }
            ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
            Thread.ofVirtual().name("precompute-factor").start(() ->
                runJob(() -> precomputeService.precomputeAll(from, to),
                    () -> eventBus.publishEvent(new AnalysisEvents.PrecomputeCompleted(from, to, "all")),
                    e -> eventBus.publishEvent(new AnalysisEvents.PrecomputeFailed(
                        from, to, "all", e.getMessage()))));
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
        @Override public void handle(HttpExchange ctx) throws Exception {
            String fromStr = queryParam(ctx, "from", MarketTime.today().minusYears(3).toString());
            String toStr = queryParam(ctx, "to", MarketTime.today().toString());
            var from = dateParam(fromStr, null, "from"); var to = dateParam(toStr, null, "to");
            if (techPrecomputeService.isRunning()) {
                throw new ApiException(409, "技术指标预计算正在运行中");
            }
            ctx.sendJson(202, Map.of("status","started","from",from.toString(),"to",to.toString()));
            Thread.ofVirtual().name("precompute-tech").start(() ->
                runJob(() -> techPrecomputeService.precomputeAll(from, to),
                    () -> eventBus.publishEvent(new AnalysisEvents.PrecomputeCompleted(from, to, "tech")),
                    e -> eventBus.publishEvent(new AnalysisEvents.PrecomputeFailed(
                        from, to, "tech", e.getMessage()))));
        }
    }

    /**
     * 跑一个后台作业：成功 → 提交"完成"通知；失败 → 发"失败"通知。
     *
     * <p>**为什么"完成"要走作用域的延迟动作**：通知是外部广播，订阅方抛错或总线已关
     * 都可能让它炸。直接写在 try 里时，它一炸就落进 catch，于是**成功跑完的作业被报成失败**
     * （回测侧踩过同一个坑：结果文件在、状态却是 FAILED）。
     *
     * <p>"失败"通知不能延迟：作用域失败会**丢弃**延迟动作（框架文档的托盘语义），
     * 而失败通知恰恰必须在失败时发出去，所以它留在 catch 里直接发。
     *
     * <p>包内可见是为了让测试直接驱动，不必真跑预计算。
     */
    public static void runJob(Runnable work, Runnable onCompleted, java.util.function.Consumer<Exception> onFailed) {
        com.jujin.freeway.commons.scoped.Defer.within(() -> {
            try {
                work.run();
                com.jujin.freeway.commons.scoped.Defer.defer("notify-completed", onCompleted);
            } catch (Exception e) {
                LOG.error("Background job failed", e);
                onFailed.accept(e);
            }
        });
    }

    /** POST /api/precompute/reset/tech — 清空 tech_indicators 表。 */
    public static final class PrecomputeResetTech implements RouteHandler {
        private final com.jujin.agent.storage.port.FactorMaintenancePort store;
        public PrecomputeResetTech(@Inject com.jujin.agent.storage.port.FactorMaintenancePort store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (FactorPrecomputeService.isRunning() || PrecomputeGlobals.step("tech").running) {
                throw new ApiException(409, "预计算正在运行中，不能清空技术指标数据");
            }
            store.truncateTech();
            ctx.sendJson(200, Map.of("status", "tech_truncated"));
        }
    }

    /** GET /api/precompute/tech-status — 技术指标独立进度。 */
    public static final class PrecomputeTechStatus implements RouteHandler {
        @Inject public PrecomputeTechStatus() {}
        @Override public void handle(HttpExchange ctx) throws Exception {
            var tech = PrecomputeGlobals.step("tech");
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.PrecomputeTechStatus(
                tech.running,
                tech.total > 0 ? tech.done * 100 / tech.total : 0,
                tech.total, tech.done));
        }
    }
}
