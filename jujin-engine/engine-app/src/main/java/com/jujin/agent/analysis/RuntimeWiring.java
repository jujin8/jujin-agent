package com.jujin.agent.analysis;

import com.jujin.agent.assess.assembly.PipelineAssembly;
import com.jujin.agent.assess.contract.PipelineContract;
import com.jujin.agent.scheduler.InMemorySchedulerJobs;
import com.jujin.agent.scheduler.InMemorySchedulerLease;
import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.agent.scheduler.ScheduledTasks;
import com.jujin.agent.scheduler.SchedulerCoordinator;
import com.jujin.agent.scheduler.SchedulerJobPort;
import com.jujin.agent.scheduler.SchedulerLeasePort;
import com.jujin.agent.scheduler.SchedulerMode;
import com.jujin.agent.scheduler.SchedulerEnvAliases;
import com.jujin.agent.scheduler.SchedulerSettings;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 启动钩子 —— 图预热、契约模式、调度器、以及容器关闭时的线程池回收。
 *
 * <p>全部是"启动后立刻要做"的事，而不是"某个服务怎么构造"，所以单独一块。
 * 顺序由 {@code after("data.warmup")} 保证：调度要先站住，数据预热要先跑完。
 *
 * <h2>为什么图预热放在启动期</h2>
 * DAG 装配前移到启动期：图校验/handler 计划/契约校验的错配（rounds vs 图、
 * 非法词汇）在 boot 响亮失败，不再潜伏到第一次诊断请求。
 */
final class RuntimeWiring {

    private static final Logger LOG = LoggerFactory.getLogger(RuntimeWiring.class);

    /** 契约校验模式：QUIET|WARN|ERROR（analysis.contract-mode 钩子消费）。 */
    private static final SymbolSpec<String> CONTRACT_MODE =
        SymbolSpec.of("agent.pipeline.contract-mode", String.class, "WARN", v -> v);

    /**
     * 基础设施调度是否允许本副本参与选主。
     *
     * <p>默认 auto：多副本靠 `cloud_scheduler_lease` 自动选主，只有 leader 注册/启动
     * collect/batch/watch。裸环境变量优先于配置源（与部署习惯一致）。
     */
    static boolean infrastructureSchedulerEnabled(
            com.jujin.freeway.ioc.symbol.SymbolSource cfg) {
        return SchedulerMode.resolve(cfg) != SchedulerMode.OFF;
    }

    /**
     * cloud 的 RunStore/JobStore 是多个进程共享的，不能在任意副本启动时把
     * 其它副本正在执行的状态盲改成 INTERRUPTED。cloud 的恢复由 durable queue
     * lease 和对应 worker 负责；local 仍使用启动 sweep。
     */
    private static boolean cloudSharedRuntime(Container c) {
        try {
            String profile = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve(SymbolSpec.of("agent.profile", String.class, "local", v -> v));
            return "cloud".equalsIgnoreCase(profile);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private final FlowWiring flow;

    RuntimeWiring(FlowWiring flow) {
        this.flow = flow;
    }

    void bind(Binder b) {
        // local: 公共数据版本化 ingest 清理是 no-op；cloud module 用 CloudDataRetention primary 覆盖。
        b.bind(com.jujin.agent.runtime.maintenance.PublicDataMaintenancePort.class)
            .to(c -> com.jujin.agent.runtime.maintenance.PublicDataMaintenancePort.NOOP);
        b.bind(com.jujin.agent.runtime.maintenance.ObjectStorageCapacityPort.class)
            .to(c -> com.jujin.agent.runtime.maintenance.ObjectStorageCapacityPort.NOOP);
        // 静态全局业务配置（分析师 LLM 预算 / LLM 并发槽位）的唯一初始化点：
        // 走容器 SymbolSource（-D/env/config.json/CLI 同一条链），避免各自在
        // static 初始化里读环境导致优先级分叉。
        b.contribute(RuntimeHook.class).add("analysis.runtime-config", new RuntimeHook() {
            @Override public void start(Container c) {
                var cfg = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class);
                com.jujin.agent.assess.analyst.AnalystBudgetConfig.configure(cfg);
                com.jujin.agent.assess.llm.LlmClientDefault.configureGlobalConcurrency(cfg);
                LOG.info("[config] analyst budget={}s, llm concurrency={}",
                    com.jujin.agent.assess.analyst.AnalystBudgetConfig.seconds(),
                    com.jujin.agent.assess.llm.LlmClientDefault.globalConcurrencyPermits());
            }
        });
        b.contribute(RuntimeHook.class).add("analysis.graph.warmup", new RuntimeHook() {
            @Override public void start(Container c) { c.get(PipelineAssembly.class).ensureReady(); }
        });
        // 契约校验模式接配置（ERROR 档不再是无人配置的死代码）
        b.contribute(RuntimeHook.class).add("analysis.contract-mode", new RuntimeHook() {
            @Override public void start(Container c) {
                String v = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                    .resolve(CONTRACT_MODE);
                try {
                    PipelineContract.configure(
                        PipelineContract.Mode.valueOf(v.trim().toUpperCase(java.util.Locale.ROOT)));
                } catch (IllegalArgumentException e) {
                    LOG.warn("agent.pipeline.contract-mode='{}' 非法（QUIET|WARN|ERROR），回落 WARN", v);
                    PipelineContract.configure(PipelineContract.Mode.WARN);
                }
            }
        });

        // 基础设施调度：local 单进程用内存租约/任务锁；cloud 用 PostgreSQL 实现
        // 覆盖为 primary（见 AgentCloudModule）。绑定必须在 coordinator 之前完成。
        b.bind(SchedulerLeasePort.class).to(InMemorySchedulerLease.class);
        b.bind(SchedulerJobPort.class).to(InMemorySchedulerJobs.class);
        b.bind(SchedulerCoordinator.class).to(SchedulerCoordinator.class);
        // 历史 AGENT_SCHEDULER_* 别名：作为配置链的一层接入，而不是在业务类里直接读 env。
        b.contribute(com.jujin.freeway.ioc.symbol.SymbolProvider.class)
            .add(new SchedulerEnvAliases(SchedulerSettings.KEYS));
        // 长任务记录：一条 run 一个文件（runtime/runs/<id>.json），跨重启可见。
        // 放这里而不是 StorageWiring：它不是行情数据，是运行时基础设施。

        // 长任务状态（回测/批量评分/预计算/回填）：一条 job 一个文件（runtime/jobs/<id>.json）。
        // 与 RunStore 同理属于运行时基础设施，不是 data.db 的表级实现；用 FQN 引用
        // （端口化守卫只放行 runtime 端口，不放行上层 import storage.db）。

        // 长任务的启动改写：上次没跑完的 run 一律标 INTERRUPTED。
        // **不能省**：否则界面上会挂着一个"进行中 3 天"的 run —— 那比报错更误导。
        // 放在存储预热之后（要读 runtime/runs 目录），早于调度器（它可能马上提交新 run）。
        b.contribute(RuntimeHook.class).add("agent.runs.sweep", new RuntimeHook() {
            @Override public void start(Container c) {
                if (cloudSharedRuntime(c)) {
                    LOG.info("[run] cloud shared run store: 跳过启动盲清理，等待 durable queue lease 恢复");
                    return;
                }
                try {
                    // 走接口：容器里拿到的是代理，`instanceof 实现类` 会静默失效（踩过）
                    var store = c.get(com.jujin.agent.runtime.run.RunStore.class);
                    int swept = store.interruptLeftovers(
                        "进程在本次 run 结束前退出（重启/崩溃），已标记为中断");
                    if (swept > 0) LOG.warn("[run] 上次有 {} 个 run 未正常结束，已标记中断", swept);
                } catch (Exception e) {
                    LOG.warn("run 残留改写失败: {}", e.getMessage());
                }
            }
        }).after("data.warmup");

        // 长任务（回测/批量评分/预计算/回填）的启动改写：上次没跑完的 job 一律标 INTERRUPTED。
        // 与 run 同理 —— 否则状态面会挂着一个"进行中"的任务，而执行它的进程早就没了。
        // 放在 run 清理之后、调度器之前：调度器一起来就可能提交新的批量/预计算任务。
        b.contribute(RuntimeHook.class).add("agent.jobs.sweep", new RuntimeHook() {
            @Override public void start(Container c) {
                if (cloudSharedRuntime(c)) {
                    LOG.info("[job] cloud shared job store: 跳过启动盲清理（执行租约负责恢复）");
                    return;
                }
                try {
                    var store = c.get(JobStore.class);
                    int swept = 0;
                    for (String kind : java.util.List.of(
                            "backtest", "batch-score", "precompute", "data-backfill")) {
                        swept += store.interruptRunning(kind,
                            "进程在本次任务结束前退出（重启/崩溃），已标记为中断");
                    }
                    if (swept > 0) LOG.warn("[job] 上次有 {} 个长任务未正常结束，已标记中断", swept);
                } catch (Exception e) {
                    LOG.warn("job 残留改写失败: {}", e.getMessage());
                }
            }
        }).after("data.warmup");

        // 排队输入的启动恢复：必须在存储预热之后（要读会话目录），且早于调度器
        // —— 调度器一起跑就会有人提交轮次，那时队列还没捡回来，meta 会显示 0 条。
        b.contribute(RuntimeHook.class).add("agent.queue.recovery", new RuntimeHook() {
            @Override public void start(Container c) {
                try {
                    c.get(com.jujin.agent.harness.loop.QueueRecovery.class).recover();
                } catch (Exception e) {
                    LOG.warn("排队输入恢复失败: {}", e.getMessage());
                }
            }
        }).after("data.warmup");

        // ── Central ScheduleManager — replaces auto.diag + auto.reflect ──
        // Default schedule (overridable via config/agent.scheduler.* env/sysprop):
        //   collect   30 15 * * 1-5  K-line + sector + alerts
        //   batch     0  17 * * 1-5  quantitative scoring + recommendations
        //   reflect   0  6  * * 1-5  resolve pending memory entries
        //   cleanup   0  3  * * *    purge old checkpoints + stale data
        //   content-audit 0 4 * * *  document/report index consistency
        //   backtest  0  4  * * 1    run strategy backtest
        b.contribute(RuntimeHook.class).add("agent.scheduler", new RuntimeHook() {

            @Override
            public void start(Container c) {
                var cfg = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class);
                var coordinator = c.get(SchedulerCoordinator.class);

                // ── collect: full market stale-only K-line + sector + alerts ──
                coordinator.register("collect", SchedulerSettings.get(cfg, SchedulerSettings.COLLECT, "30 15 * * 1-5"),
                    () -> ScheduledTasks.collect(c));

                // ── watch: 事件盯盘（价格/公告/财报/资金流；合并后只读复核）──
                coordinator.register("watch", SchedulerSettings.get(cfg, SchedulerSettings.WATCH,
                        "0,10,20,30,40,50 9,10,11,13,14,15 * * 1-5"),
                    () -> ScheduledTasks.watch(c));
                // 盘中价格预警单独每分钟扫一次：只读实时报价，不做公告/资金流/LLM 复核。
                coordinator.register("watch-quotes", SchedulerSettings.get(cfg,
                        "agent.scheduler.watch-quotes", "* 9,10,11,13,14,15 * * 1-5"),
                    () -> ScheduledTasks.watchQuotes(c));

                // ── weekly-collect: 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）──
                coordinator.register("weekly-collect", SchedulerSettings.get(cfg, SchedulerSettings.WEEKLY_COLLECT, "0 14 * * 6"),
                    () -> ScheduledTasks.weeklyCollect(c));

                // ── batch: full quantitative scoring + recommendations ──
                coordinator.register("batch", SchedulerSettings.get(cfg, SchedulerSettings.BATCH, "0 17 * * 1-5"),
                    () -> ScheduledTasks.batch(c));

                // ── reflect: resolve pending memory entries ──
                coordinator.register("reflect", SchedulerSettings.get(cfg, SchedulerSettings.REFLECT, "0 6 * * 1-5"),
                    () -> ScheduledTasks.reflect(c));

                // ── cleanup: purge old checkpoints + stale outputs ──
                // 修复：注释声明"cleanup 0 3 * * *"但从未注册 → 检查点/批量输出/节点缓存
                // 无限累积。TTL：checkpoint 1 天；batch 输出 / 回测快照 / 节点缓存 /
                // 分析师会话缓存 14 天。
                coordinator.register("cleanup", SchedulerSettings.get(cfg, SchedulerSettings.CLEANUP, "0 3 * * *"),
                    () -> ScheduledTasks.cleanup(c));

                // ── content-audit: 账户内容索引与对象正文一致性（每日）──
                coordinator.register("content-audit", SchedulerSettings.get(cfg, SchedulerSettings.CONTENT_AUDIT, "0 4 * * *"),
                    () -> ScheduledTasks.auditContentIndex(c));

                coordinator.start();
            }

            @Override
            public void stop(Container c) {
                try { c.get(SchedulerCoordinator.class).stop(); }
                catch (Exception e) { LOG.warn("scheduler stop failed: {}", e.getMessage()); }
                // 用户定时任务循环 —— **入口必须先停**：它每 tick 会把到期任务丢进新线程，
                // 若拖到 container.close 之后（那时存储已在关），就会冒出"任务跑到一半存储已关"。
                // 框架保证 hook 的 stop 先于 container.close 执行，所以放这里。
                // （此前 ScheduleLoop.stop() 写了却全项目零调用点。）
                try { c.get(com.jujin.agent.scheduler.ScheduleLoop.class).stop(); }
                catch (Exception e) { LOG.warn("user schedule loop stop failed: {}", e.getMessage()); }
                var ex = flow.executor();
                if (ex != null) ex.shutdown();  // 关并行 DAG 线程池（虚线程无常驻占用，shutdown 防关闭后误提交）
                // 异步一轮的线程池：线程是 daemon，进程退出不会卡；但**不关就没人负责**
                // （原来这个 shutdown 全项目零调用点）。关掉之后新提交会明确报"忙"，
                // 而不是在已死亡的池里静默积压。
                try { c.get(com.jujin.agent.harness.loop.AsyncTurns.class).shutdown(); }
                catch (Exception e) { LOG.warn("async turns stop failed: {}", e.getMessage()); }
            }
        // **顺序是声明的，不是碰巧的**：钩子按"启动逆序"停，所以写 after 意味着先停。
        // 这里必须晚于 data.cache.shutdown 启动 ⇒ 早于它停止 ——
        // 否则缓存先关、调度循环还在触发新任务，就是"任务跑到一半存储已关"。
        // （在此之前两者是兄弟节点，彼此没有约束，顺序取决于注册顺序。）
        }).after("data.warmup", "data.cache.shutdown");
    }
}
