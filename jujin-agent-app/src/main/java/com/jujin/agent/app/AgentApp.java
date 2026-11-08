package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class AgentApp {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AgentApp.class);

    // 惰性求值：布局要到 main 的第 0 步才安装（StoragePaths.install），
    // 类初始化时求值会固定成默认根。
    private static Path runtimeDir() { return StoragePaths.root().resolve("runtime"); }
    private static Path pidFile() { return StoragePaths.root().resolve(StoragePaths.RUNTIME_PID); }

    public static void main(String[] args) throws Exception {
        // ═══════════════════════════════════════════════════════════
        // 第 0 步：定下三个根 —— **必须早于任何目录创建与容器构建**
        //   StoragePaths 的默认值来自环境变量，但"该用哪个公开数据根"需要看
        //   真实文件系统才能定（JJ_DATA 显式指定 / $APP/data / 首次初始化），
        //   这不是静态初始化能做的事。
        // ═══════════════════════════════════════════════════════════
        var probe = com.jujin.agent.data.DataRootProbe.resolve(
            com.jujin.agent.data.EnvCascade::resolve,
            Path.of(System.getProperty("user.home")),
            StoragePaths.app());
        for (var p : probe.problems()) {
            if (p.fatal()) LOG.error("[layout] {}: {}", p.kind(), p.detail());
            else LOG.warn("[layout] {}: {}", p.kind(), p.detail());
        }
        if (probe.fatal()) {
            LOG.error("[layout] 启动中止 —— 公开数据根不可用（详见上面的 layout 日志）");
            System.exit(2);
        }
        StoragePaths.install(probe.layout());
        LOG.info("[layout] {}", probe.layout().describe());
        try {
            if (com.jujin.agent.data.DataRootProbe.initialize(probe.layout())) {
                LOG.info("[layout] 公开数据根已初始化: {}", probe.layout().data());
            }
        } catch (IOException e) {
            // 建不出来就别继续：后面的失败会以 SQLITE_CANTOPEN 的形式散落在各处
            LOG.error("[layout] 公开数据根初始化失败 {}: {}", probe.layout().data(), e.getMessage());
            System.exit(2);
        }

        Files.createDirectories(runtimeDir());

        // 嵌入式 H2/CORS 默认值已下沉到 AgentConfigLoader（最低优先级地板层，
        // 由 provider 链顺序保证任何显式值都赢）— 此处不再 System.setProperty
        // （TIER_SYS_PROPS 会反压 application.* 文件层用户值）。

        // ── Logging (Freeway 经 freeway-logging.properties 统一接管) ──
        var logDir = StoragePaths.root().resolve(StoragePaths.LOGS);
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        // 仅当用户未显式指定时才设默认（旧实现无条件覆盖 -Dfreeway.log.file*）
        if (System.getProperty("freeway.log.file") == null) {
            System.setProperty("freeway.log.file", logDir.resolve("agent.log").toString());
        }
        if (System.getProperty("freeway.log.file.scheduler.path") == null) {
            System.setProperty("freeway.log.file.scheduler.path",
                logDir.resolve("scheduler.log").toString());
        }
        if (System.getProperty("freeway.log.file.backtest-trade.path") == null) {
            System.setProperty("freeway.log.file.backtest-trade.path",
                logDir.resolve("backtest-trade.log").toString());
        }

        // freeway 1.5.6: config 在此处 eager 装配（FreewayApp 只在未给 config 时
        // 才消费 .args()，故 CLI 参数由 load() 一次性收口，不再二次传递）。
        // ═══════════════════════════════════════════════════════════
        // 目录布局：**必须在容器创建之前**
        //   容器一建，各 store 构造器就会在目标根下建目录、DbModule 会打开（新建）空库
        //   —— 那之后再迁移，"目标已存在"会把真正的大件数据全挡在旧位置
        //   （2026-11-06 真实事故：4.6G 公开数据在迁移后被判定为"目标已存在"而留在旧根）
        // ═══════════════════════════════════════════════════════════
        com.jujin.agent.data.StoragePaths.ensureRoots();
        try {
            com.jujin.agent.data.db.LayoutMigration.run(
                com.jujin.agent.data.StoragePaths.root(),
                com.jujin.agent.data.StoragePaths.data(),
                com.jujin.agent.data.StoragePaths.app(),
                "0.1.12");
        } catch (RuntimeException e) {
            LOG.warn("目录布局迁移跳过: {}", e.getMessage());
        }

        var app = FreewayApp.create(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new com.jujin.agent.web.HttpModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(AgentConfigLoader.load(AgentApp.class.getClassLoader(), args))
            .start();

        // ── Attach named-file log handlers (Freeway's JULEnhancer named-file
        //     mechanism doesn't attach handlers reliably — workaround for now) ──
        attachNamedFileHandler("com.jujin.agent.scheduler", logDir.resolve("scheduler.log"));
        attachNamedFileHandler("com.jujin.agent.backtest.trade", logDir.resolve("backtest-trade.log"));

        // ── PID file ──────────────────────────────────────────
        writePid(ProcessHandle.current().pid());

        // ── Shutdown hook: clean PID file ─────────────────────
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(pidFile()); } catch (Exception ignored) {}
        }));

        // 端口/LLM 状态从容器级联读（application.* / env / CLI 全可见；
        // 旧实现走 ConfigBootstrap，只能看见 sysprop/env/config.json）
        // 公开库 schema 引导：五个库建表 + 迁移到位。
        // **必须在任何采集/查询之前** —— 否则第一次写入时各自懒建，
        // 失败点会分散在业务逻辑里，看不出是 schema 问题。
        try {
            app.get(com.jujin.agent.data.db.PublicDatabases.class).bootstrapAll();
        } catch (RuntimeException e) {
            LOG.error("公开库 schema 引导失败（数据功能将不可用）: {}", e.getMessage());
        }

        // 渠道限流**唯一来源**：整张表一次注册（各客户端不再各自 register）
        try {
            com.jujin.agent.data.ChannelPolicies.registerAll(app.get(SymbolSource.class));
        } catch (RuntimeException e) {
            LOG.warn("渠道限流注册失败: {}", e.getMessage());
        }

        // 用户定时任务循环（schedule 表 → 到点跑一轮 agent）
        try {
            app.get(com.jujin.agent.scheduler.ScheduleLoop.class).start();
        } catch (RuntimeException e) {
            // 带根因：只打最外层会得到 "Unable to construct X"，看不出缺哪个依赖
            var cause = e;
            while (cause.getCause() != null) cause = (RuntimeException) cause.getCause();
            LOG.warn("用户定时任务循环启动失败: {} / 根因: {}", e.getMessage(), cause.getMessage());
        }

        var symbols = app.get(SymbolSource.class);
        String port = symbols.resolve("freeway.http.server.port", "8080");
        String llmKey = symbols.resolve("LLM_API_KEY", null);
        LOG.info("jujin-agent started on http://localhost:{}", port);
        LOG.info("  PID: {}", ProcessHandle.current().pid());
        LOG.info("  LLM: {}", llmKey != null && !llmKey.isBlank() ? "enabled" : "disabled");
        // 轮数可配置（DIAGNOSIS_DEBATE_ROUNDS / DIAGNOSIS_RISK_ROUNDS），但启动时看不到 →
        // 调参得翻代码。打出来，运维与实验都能当场确认当前值。
        // 一次性：把混在公开库里的账户私有表搬进账户库（幂等；失败不阻塞启动）
        try {
            var ledgerStore = app.get(com.jujin.agent.data.db.AttributionStore.class);
            var pubDb = app.get(com.jujin.freeway.db.Database.class);
            com.jujin.agent.data.db.LegacyAccountMigration.run(
                pubDb, ledgerStore, com.jujin.agent.data.db.AttributionStore.DEFAULT_ACCOUNT);
        } catch (RuntimeException e) {
            LOG.warn("存量账户数据迁移跳过: {}", e.getMessage());
        }
        LOG.info("  debate rounds: {} / risk rounds: {}",
            symbols.resolve("DIAGNOSIS_DEBATE_ROUNDS",
                String.valueOf(com.jujin.agent.analyst.KEY.DEFAULT_DEBATE_ROUNDS)),
            symbols.resolve("DIAGNOSIS_RISK_ROUNDS",
                String.valueOf(com.jujin.agent.analyst.KEY.DEFAULT_RISK_ROUNDS)));

        // 主线程永久保持（join 自身 = 永不返回）：修复 main 返回后 JVM 因
        // 无非守护线程静默退出——表现为服务运行一段时间后进程消失（回填、
        // 异步任务被中断）。SIGTERM/shutdown hook 仍正常触发。
        Thread.currentThread().join();
    }

    /** Attach a JULFileHandler to the scheduler logger for separate log file. */
    private static void attachNamedFileHandler(String loggerName, Path logFile) throws IOException {
        var logger = Logger.getLogger(loggerName);
        if (logger.getHandlers().length > 0) return; // already attached by Freeway
        // freeway 1.5.2: the 4-arg convenience ctor is gone; flushIntervalMs=250
        // is what it delegated to (JULFileHandler.DEFAULT_FLUSH_INTERVAL_MS).
        var handler = new JULFileHandler(logFile.toString(),
            104857600L, 30, true, 250L);
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
    }

    private static void writePid(long pid) {
        try { Files.writeString(pidFile(), String.valueOf(pid)); }
        catch (Exception e) {
            LOG.warn("Failed to write PID file: {}", e.getMessage());
        }
    }
}
