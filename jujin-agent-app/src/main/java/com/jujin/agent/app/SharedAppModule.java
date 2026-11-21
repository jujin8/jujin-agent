package com.jujin.agent.app;

import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.web.support.ApiException;
import com.jujin.agent.web.support.SseBroadcaster;
import com.jujin.agent.market.client.WebhookClient;
import com.jujin.freeway.http.ErrorResponse;
import com.jujin.freeway.http.filter.ErrorMapper;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class SharedAppModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(SharedAppModule.class);

    @Override
    public void bind(Binder binder) {
        // ── 公开数据库（SQLite，布局见 STORAGE.md）─────────────────────
        // 四库布局：quote.db / reference.db / factor.db（+ 私有账户库），
        // 由 DbModule 按 freeway.db.* 打开（默认值见 AgentConfigLoader 内嵌默认值）。
        // 快照类库（quote / snapshot）可独立归档：删除文件重启即从 KlineStore 重建，
        // 不影响业务库。连接池参数与账户库共用 freeway.db.pool.*（config.json 可覆盖）。
        // 库膨胀不自动压缩：SQLite 删行不缩文件，RetentionSweep 只提示人工 VACUUM。
        // 回测快照库由 DataModule 的 MarketDatabase lazy provider 持有
        //（配置读框架级联、首用才建池、随 shutdown 关闭）— 旧版在此 bind 期
        // 用手造配置链急切建池：看不见 config 文件 tier（与主库凭证观感分裂），
        // 且预热连接与启动维护竞争。

        // ── Named log files 重挂：JUL LogManager 惰性初始化会清掉 bootstrap 阶段
        //    挂上的 named file handler（scheduler/backtest-trade 等），框架约定由
        //    应用在 runtime 就绪后调 applyNamedFileLoggers() 补挂（否则文件静默停更）。
        binder.contribute(RuntimeHook.class).add(
            "app.log.named-files",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    com.jujin.freeway.commons.logging.LogBootstrap.applyNamedFileLoggers();
                }
            });

        // ── 对话历史已并入会话事件流（`message` 事件）──
        // `ChatMemory` / `ChatMessage` 已删除：两套存储 = 两条时间线，
        // 而"历史里有的、事件流里没有"这种不一致无从判断。现在只有一个真相。

        // ── Metrics collector (consumed by web/handler/MetricsHandler) ──
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);
        // 会话级工具证据健康指标（/api/metrics/tool-freshness）
        binder.bind(ToolFreshnessHealth.class).to(ToolFreshnessHealth.class);

        // ── WebHook 有界发送器（两处事件钩子共用，见 WebhookNotifier）──
        binder.bind(WebhookNotifier.class).to(WebhookNotifier.class);

        // ── 设置页密钥读写（全局 config.json + 账户级 account_secret）──
        binder.bind(com.jujin.agent.app.settings.ApiKeyStore.class)
            .to(com.jujin.agent.app.settings.ApiKeyStore.class);
        binder.bind(com.jujin.agent.storage.db.AccountSecretsStore.class)
            .to(com.jujin.agent.storage.db.AccountSecretsStore.class);
        binder.bind(com.jujin.agent.storage.secret.AccountSecretRepository.class)
            .to(com.jujin.agent.storage.db.AccountSecretsStore.class);
        binder.bind(com.jujin.agent.storage.db.AccountSettingsStore.class)
            .to(com.jujin.agent.storage.db.AccountSettingsStore.class);
        binder.bind(com.jujin.agent.storage.setting.AccountSettingRepository.class)
            .to(com.jujin.agent.storage.db.AccountSettingsStore.class);
        binder.bind(com.jujin.agent.app.settings.AccountSecretResolver.class)
            .to(com.jujin.agent.app.settings.AccountSecretResolver.class);
        // 两个端口指向同一个实例：账户密钥只有一份真相
        binder.bind(com.jujin.agent.storage.secret.AccountSecretLookup.class)
            .to(c -> c.get(com.jujin.agent.app.settings.AccountSecretResolver.class));
        binder.bind(com.jujin.agent.assess.llm.LlmCredentialSource.class)
            .to(c -> c.get(com.jujin.agent.app.settings.AccountSecretResolver.class));
        // 账户生效的模型/网关：LLM 路由、诊断指纹、抓取复用判定共用同一实例
        binder.bind(com.jujin.agent.app.settings.AccountLlmSettingsResolver.class)
            .to(com.jujin.agent.app.settings.AccountLlmSettingsResolver.class);
        binder.bind(com.jujin.agent.assess.llm.LlmSettingsSource.class)
            .to(c -> c.get(com.jujin.agent.app.settings.AccountLlmSettingsResolver.class));
        binder.bind(com.jujin.agent.assess.core.LlmModelKeySource.class)
            .to(c -> c.get(com.jujin.agent.app.settings.AccountLlmSettingsResolver.class));
        binder.bind(com.jujin.agent.storage.setting.LlmGatewayLookup.class)
            .to(c -> c.get(com.jujin.agent.app.settings.AccountLlmSettingsResolver.class));

        // ── 单机首启向导（cloud 下 handler 返回 404，但容器仍需可装配）──
        binder.bind(com.jujin.agent.app.setup.SetupVerificationCache.class)
            .to(com.jujin.agent.app.setup.SetupVerificationCache.class);
        binder.bind(com.jujin.agent.app.setup.BackfillStatusSource.class)
            .to(com.jujin.agent.app.setup.DataBackfillSetupSource.class);
        binder.bind(com.jujin.agent.app.setup.StockIndexSize.class)
            .to(com.jujin.agent.app.setup.StockInfoIndexSize.class);
        binder.bind(com.jujin.agent.assess.llm.SetupLlmTester.class)
            .to(com.jujin.agent.assess.llm.SetupLlmTester.class);
        binder.bind(com.jujin.agent.app.setup.SetupStatusService.class)
            .to(com.jujin.agent.app.setup.SetupStatusService.class);

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    var bus = c.get(EventBus.class);
                    var sse = c.get(SseBroadcaster.class);
                    // EventBus 按具体类精确匹配 — 接口订阅永不触发（历史缺陷）。
                    // 必须对每个 record 类型分别订阅。
                    var handler = (java.util.function.Consumer<NotifyEvent>) event -> {
                        sse.broadcast(event.toSse());
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) {
                            c.get(WebhookNotifier.class).notify(msg);
                        }
                    };
                    subscribeAgent(bus, handler, NotifyEvent.DataCollectStarted.class);
                    subscribeAgent(bus, handler, NotifyEvent.DataCollectProgress.class);
                    subscribeAgent(bus, handler, NotifyEvent.DataCollectDone.class);
                    subscribeAgent(bus, handler, NotifyEvent.DataCollectFailed.class);
                    subscribeAgent(bus, handler, NotifyEvent.DiagnosisStarted.class);
                    subscribeAgent(bus, handler, NotifyEvent.DiagnosisDone.class);
                    subscribeAgent(bus, handler, NotifyEvent.DiagnosisFailed.class);
                    subscribeAgent(bus, handler, NotifyEvent.FreshnessAlert.class);
                    subscribeAgent(bus, handler, NotifyEvent.PriceAlert.class);
                    subscribeAgent(bus, handler, NotifyEvent.WatchReview.class);
                }

                private void subscribeAgent(EventBus bus, java.util.function.Consumer<NotifyEvent> handler,
                                            Class<? extends NotifyEvent> type) {
                    bus.subscribeEvent(type, handler::accept);
                }

                private String toNotify(NotifyEvent event) {
                    return switch (event) {
                        case NotifyEvent.DiagnosisDone d -> "诊股完成: " +
                            d.code() +
                            " " +
                            d.decision() +
                            " (" +
                            d.confidence() +
                            "%)";
                        case NotifyEvent.DiagnosisFailed f -> "诊股失败: " +
                            f.code() +
                            " — " +
                            f.error();
                        case NotifyEvent.DataCollectDone d -> "数据采集: " +
                            d.collected() +
                            " 条";
                        case NotifyEvent.DataCollectFailed f -> "采集失败: " +
                            f.error();
                        case NotifyEvent.FreshnessAlert a -> "数据新鲜度: " +
                            a.code() +
                            " 最新K线: " +
                            a.latestDate();
                        case NotifyEvent.PriceAlert a -> "价格预警: " +
                            a.name() +
                            "(" + a.code() + ") " +
                            a.direction() + " " +
                            a.targetPrice().toString();
                        // 盯盘复核只走 SSE，不推到外部 webhook（P1-1 暂不做公网入口）。
                        case NotifyEvent.WatchReview ignored -> null;
                        default -> null;
                    };
                }
            }
        ).before("data.warmup");

        // ── 回测 / 评分域事件 → SSE + WebHook（EventBus 事件化） ──
        binder.contribute(RuntimeHook.class).add(
            "backtest.events",
            new RuntimeHook() {
                private com.jujin.agent.analysis.event.ProgressEventsPublisher publisher;

                @Override
                public void start(Container c) {
                    var bus = c.get(EventBus.class);
                    var sse = c.get(SseBroadcaster.class);
                    // 预计算/批量评分进度 → 事件（2s 采样节流, 零侵入 quant 模块）
                    publisher = new com.jujin.agent.analysis.event.ProgressEventsPublisher(
                        bus, c.get(com.jujin.agent.quant.score.BatchScoringService.class));
                    publisher.start();
                    bus.subscribeEvent(com.jujin.agent.quant.backtest.BacktestEvents.Started.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribeEvent(com.jujin.agent.quant.backtest.BacktestEvents.Progress.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                        });
                    bus.subscribeEvent(com.jujin.agent.quant.backtest.BacktestEvents.Completed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "回测完成: " + e.strategyId() + " 收益 "
                                + Math.round(e.metrics().totalReturn() * 10000) / 100.0 + "%");
                            // 写完就回填：回测本身有全部历史 K 线，**当下就能算出 T+N 收益**，
                            // 不需要等定时任务。today 给一个足够晚的日期，让每条都算"已到期"；
                            // 区间尾部的判断仍会因为"没有未来数据"写成 null（口径：数据不足绝不填 0）
                        });
                    bus.subscribeEvent(com.jujin.agent.quant.backtest.BacktestEvents.Failed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "回测失败: " + e.runId() + " — " + e.error());
                        });
                    bus.subscribeEvent(com.jujin.agent.quant.backtest.BacktestEvents.OrderExecuted.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribeEvent(com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "批量评分完成: " + e.totalScored() + " 只");
                        });
                    bus.subscribeEvent(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "预计算完成(" + e.kind() + "): " + e.from() + " ~ " + e.to());
                        });
                    bus.subscribeEvent(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed.class,
                        e -> {
                            sse.broadcast(sseJson(e));
                            notify(c, "预计算失败(" + e.kind() + "): " + e.error());
                        });
                    bus.subscribeEvent(com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeProgress.class,
                        e -> sse.broadcast(sseJson(e)));
                    bus.subscribeEvent(com.jujin.agent.analysis.event.AnalysisEvents.BatchStatusChanged.class,
                        e -> sse.broadcast(sseJson(e)));
                }

                @Override
                public void stop(Container c) {
                    if (publisher != null) publisher.close();  // 停采样线程（RuntimeHook.stop 经 shutdown hook 触发）
                    try { c.get(SseBroadcaster.class).close(); } catch (Exception ignored) {}  // 停 SSE 消费者线程
                }

                /** WebHook 异步发送 — 经有界单线程串行，不阻塞发布线程（回测 VT / 预计算 VT）。 */
                private void notify(Container c, String msg) {
                    c.get(WebhookNotifier.class).notify(msg);
                }

                private String sseJson(Object event) {
                    var m = new java.util.LinkedHashMap<String, Object>();
                    switch (event) {
                        case com.jujin.agent.quant.backtest.BacktestEvents.Started e -> {
                            m.put("type", "backtest.started");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("totalDays", e.totalDays());
                            m.put("start", e.start().toString()); m.put("end", e.end().toString());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Progress e -> {
                            m.put("type", "backtest.progress");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("currentDay", e.currentDay()); m.put("totalDays", e.totalDays());
                            m.put("date", e.date().toString());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Completed e -> {
                            m.put("type", "backtest.completed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("metrics", e.metrics().toJson());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.Failed e -> {
                            m.put("type", "backtest.failed");
                            m.put("runId", e.runId()); m.put("strategyId", e.strategyId());
                            m.put("error", e.error());
                        }
                        case com.jujin.agent.quant.backtest.BacktestEvents.OrderExecuted e -> {
                            m.put("type", "backtest.order");
                            m.put("runId", e.runId()); m.put("date", e.date().toString());
                            m.put("orders", e.orders().size()); m.put("nav", e.nav());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.BatchScoresReady e -> {
                            m.put("type", "batch.scores.ready");
                            m.put("date", e.date().toString());
                            m.put("totalScored", e.totalScored()); m.put("topCount", e.topCount());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeCompleted e -> {
                            m.put("type", "precompute.completed");
                            m.put("kind", e.kind());
                            m.put("from", e.from().toString()); m.put("to", e.to().toString());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeFailed e -> {
                            m.put("type", "precompute.failed");
                            m.put("kind", e.kind()); m.put("error", e.error());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.PrecomputeProgress e -> {
                            m.put("type", "precompute.progress");
                            m.put("kind", e.kind()); m.put("done", e.done()); m.put("total", e.total());
                        }
                        case com.jujin.agent.analysis.event.AnalysisEvents.BatchStatusChanged e -> {
                            m.put("type", "batch.status");
                            m.put("running", e.running());
                            m.put("status", e.status()); m.put("totalScored", e.totalScored());
                        }
                        default -> {}
                    }
                    return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
                }
            }
        );

        // ── Unified error handling (freeway 2.0: ErrorMapper → ErrorResponse) ──
        // 框架默认 handler 优先(413/415/400), 其余异常统一 500 JSON。
        // 注意：响应只回固定文案，不泄漏内部异常消息（路径/DB/上游细节），详情进日志。
        binder.contribute(ErrorMapper.class)
            .add(ex -> {
                if (ex instanceof ApiException ae) {
                    return java.util.Optional.of(ErrorResponse.of(
                        ae.status(), "api_error", ae.getMessage()));
                }
                return java.util.Optional.empty();
            })
            .add(ex -> {
                LOG.error("Unhandled error in HTTP handler", ex);
                return java.util.Optional.of(ErrorResponse.of(
                    500, "internal_error", "internal error"));
            });

        // ── Static frontend (Freeway SPA fallback) ───────────
        // 最新 Freeway 把 history-mode fallback 收进 StaticResourceMount；
        // 后端-only 构建没有 index.html 时保持普通 fallthrough，避免启动期探针失败。
        var frontend = StaticResourceMount.classpath("/", "/frontend");
        boolean hasFrontendIndex = SharedAppModule.class.getClassLoader()
            .getResource("frontend/index.html") != null;
        if (hasFrontendIndex) {
            frontend = frontend.withSpaFallback(true);
        } else {
            frontend = frontend.withRouteFallback(true);
        }
        binder.contribute(StaticResourceMount.class).add(frontend);
        // /api/** 不是前端页面：用最具体的无资源 mount 挡住 SPA fallback，
        // 未知 API 仍是 JSON 404（框架的 SPA fallback 本身不排除 /api）。
        binder.contribute(StaticResourceMount.class)
            .add(StaticResourceMount.classpath("/api", "/frontend/__api_is_not_static"));
    }

    /**
     * WebHook 有界发送器 — 单例，被 {@code app.events}/{@code backtest.events} 共用。
     *
     * <p>旧实现每条事件起一条虚线程调发送：采集进度风暴下瞬间数千短命线程。
     * 此处收敛到单虚线程串行发送 + 失败静默丢弃（通知本就 best-effort）。
     * 容器关闭时经 {@link AutoCloseable} 停 worker。
     */
    public static final class WebhookNotifier implements AutoCloseable {
        private final WebhookClient client;
        private final java.util.concurrent.ExecutorService exec;

        @Inject
        public WebhookNotifier(WebhookClient client) {
            this.client = client;
            this.exec = java.util.concurrent.Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("webhook-notify").factory());
        }

        /** 入队发送（永不抛；关闭期拒绝提交也静默丢弃）。 */
        public void notify(String msg) {
            try {
                exec.execute(() -> {
                    try { client.send(msg); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            exec.shutdown();
        }
    }
}
