package com.jujin.agent.local;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.app.BootstrapConfig;
import com.jujin.agent.app.BuildFreshness;
import com.jujin.agent.market.wiring.DataModule;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

public final class AgentApp {

    /**
     * **日志落点必须在第一次取 logger 之前定好**。
     *
     * <p>为什么是静态块而不是 main 里：freeway 的 JUL 配置在 SLF4J provider
     * 初始化时读取（{@code JULLoggerServiceProvider} → {@code JULEnhancer.configure()}），
     * 而那个时点就是下面这行 {@code LoggerFactory.getLogger(AgentApp.class)} ——
     * 类初始化阶段，**早于 main 的任何一行**。
     *
     * <p>旧实现在 main 里设置这些属性，于是全部晚于配置读取：`freeway-logging.properties`
     * 里的相对路径 {@code logs/scheduler.log} 生效，日志跟着**当前工作目录**走。
     * 实测：仓库根出现了 {@code logs/freeway.log} / {@code logs/scheduler.log}，
     * 而 {@code ~/.jujin-agent/logs/} 里那份停在 01:11 不再更新。
     *
     * <p>静态块按文本顺序执行，所以必须写在 LOG 字段之前。
     */
    static {
        configureLogPaths();
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AgentApp.class);

    /**
     * 把日志路径钉成**绝对**路径（相对路径会随 CWD 漂移）。
     *
     * <p>只填空缺：用户显式给了 {@code -Dfreeway.log.file.scheduler.path=...} 就尊重他。
     * 根目录用 {@link StoragePaths#home()} 的默认推导（{@code JJ_HOME} 或 {@code ~/.jujin-agent}），
     * 与 {@code DataRootProbe} 的 home 推导同一条规则 —— 因此这里早求值也是对的。
     */
    public static void configureLogPaths() {
        var logDir = StoragePaths.home().resolve(StoragePaths.LOGS);
        // 目录必须先建好：handler 是在**第一次取 logger 时**（类初始化阶段）挂的，
        // 而 main 里那句 createDirectories 到那时还没执行 —— 目录不存在，文件打不开，
        // 整个命名文件静默失效（实测：配了绝对路径却一个文件都不产生）。
        try {
            java.nio.file.Files.createDirectories(logDir);
        } catch (java.io.IOException | RuntimeException e) {
            // 建不出来就退回"只有控制台"，不阻断启动
        }
        setLogPathIfAbsent("freeway.log.file", logDir.resolve("agent.log"));
        setLogPathIfAbsent("freeway.log.file.scheduler.path", logDir.resolve("scheduler.log"));
        setLogPathIfAbsent("freeway.log.file.backtest-trade.path",
            logDir.resolve("backtest-trade.log"));
    }

    private static void setLogPathIfAbsent(String key, Path path) {
        if (System.getProperty(key) == null) System.setProperty(key, path.toString());
    }

    // 惰性求值：布局要到 main 的第 0 步才安装（StoragePaths.install），
    // 类初始化时求值会固定成默认根。
    private static Path runtimeDir() { return StoragePaths.home().resolve("runtime"); }
    private static Path pidFile() { return StoragePaths.home().resolve(StoragePaths.RUNTIME_PID); }

    public static void main(String[] args) throws Exception {
        // ═══════════════════════════════════════════════════════════
        // 第 -1 步：**你跑的这个 jar 是不是当前源码构建的**
        //   2026-11-10 为此浪费过两轮"验证"：改完代码只跑了 mvn test（编译 classes），
        //   然后 java -jar 跑的是上一份产物，于是"改了没生效"。
        //   放在最前面：容器一建就会跑钩子、拉数据，那时候再报错已经晚了。
        // ═══════════════════════════════════════════════════════════
        BuildFreshness.enforce(BootstrapConfig.jarFreshness(), LOG::warn);

        // ═══════════════════════════════════════════════════════════
        // 第 0 步：定下三个根 —— **必须早于任何目录创建与容器构建**
        //   StoragePaths 的默认值来自环境变量，但"该用哪个公开数据根"需要看
        //   真实文件系统才能定（JJ_DATA 显式指定 / $APP/data / 首次初始化），
        //   这不是静态初始化能做的事。
        // ═══════════════════════════════════════════════════════════
        var probe = com.jujin.agent.storage.DataRootProbe.resolve(
            com.jujin.agent.storage.EnvCascade::resolve,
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
            if (com.jujin.agent.storage.DataRootProbe.initialize(probe.layout().data())) {
                LOG.info("[layout] 公开数据根已初始化: {}", probe.layout().data());
            }
        } catch (IOException e) {
            // 建不出来就别继续：后面的失败会以 SQLITE_CANTOPEN 的形式散落在各处
            LOG.error("[layout] 公开数据根初始化失败 {}: {}", probe.layout().data(), e.getMessage());
            System.exit(2);
        }

        // 旧 5 库布局守卫必须**在容器创建之前**：freeway 主库（reference）会被容器立刻按
        // freeway.db.url 建出来；那会在旧数据根里留下一个空 reference.db，掩盖旧布局。
        try {
            com.jujin.agent.storage.db.LegacyLayoutGuard.requireNoLegacyLayout(StoragePaths.data());
        } catch (IllegalStateException e) {
            LOG.error("数据根布局不兼容，启动中止: {}", e.getMessage());
            System.exit(2);
        }

        Files.createDirectories(runtimeDir());

        // 嵌入式 SQLite/CORS 默认值已下沉到 AgentConfigLoader（最低优先级地板层，
        // 由 provider 链顺序保证任何显式值都赢）— 此处不再 System.setProperty
        // （TIER_SYS_PROPS 会反压 application.* 文件层用户值）。

        // ── Logging ──
        // 路径已由静态块 configureLogPaths() 钉成绝对路径（见类顶部注释：必须在
        // 第一次取 logger 之前）。这里只保证目录存在。
        var logDir = StoragePaths.home().resolve(StoragePaths.LOGS);
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}

        // freeway 1.5.6: config 在此处 eager 装配（FreewayApp 只在未给 config 时
        // 才消费 .args()，故 CLI 参数由 load() 一次性收口，不再二次传递）。
        // ═══════════════════════════════════════════════════════════
        // 目录布局：**必须在容器创建之前**
        //   容器一建，各 store 构造器就会在目标根下建目录、DbModule 会打开（新建）空库
        //   —— 那之后再迁移，"目标已存在"会把真正的大件数据全挡在旧位置
        //   （2026-11-06 真实事故：4.6G 公开数据在迁移后被判定为"目标已存在"而留在旧根）
        // ═══════════════════════════════════════════════════════════
        com.jujin.agent.storage.StoragePaths.ensureRoots();
        try {
            com.jujin.agent.storage.db.LayoutMigration.run(
                com.jujin.agent.storage.StoragePaths.home(),
                com.jujin.agent.storage.StoragePaths.data(),
                com.jujin.agent.storage.StoragePaths.app(),
                "0.1.12");
        } catch (RuntimeException e) {
            LOG.warn("目录布局迁移跳过: {}", e.getMessage());
        }

        var app = FreewayApp.create(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new com.jujin.agent.session.SessionModule(),
            new AnalysisModule(),
            new com.jujin.agent.local.web.HttpModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(AgentConfigLoader.load(AgentApp.class.getClassLoader(), args))
            .start();

        // 命名日志文件的**官方补救入口**：JUL 的 LogManager 懒初始化可能把已挂上的
        // handler 清掉，启动完成后调一次补挂（幂等，且同路径不会重复挂）。
        com.jujin.freeway.commons.logging.LogBootstrap.applyNamedFileLoggers();

        // ── PID file ──────────────────────────────────────────
        writePid(ProcessHandle.current().pid());

        // ── Shutdown hook: clean PID file ─────────────────────
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(pidFile()); } catch (Exception ignored) {}
        }));

        // 端口/LLM 状态从容器级联读（application.* / env / CLI 全可见；
        // 旧实现走 ConfigBootstrap，只能看见 sysprop/env/config.json）
        // 公开库 schema 引导：quote/reference/factor 建表 + 迁移到位。
        // **必须在任何采集/查询之前** —— 否则第一次写入时各自懒建，
        // 失败点会分散在业务逻辑里，看不出是 schema 问题。
        //
        // 失败 = 启动失败：迁移没成功就启动，会让"bars 还是元、代码按万元"的库继续被读写，
        // 把口径错误写进新数据（且因子口径标记可能被误写为最新，永久掩盖）。
        try {
            app.get(com.jujin.agent.storage.db.PublicDatabases.class).bootstrapAll();
        } catch (RuntimeException e) {
            var root = e;
            while (root.getCause() instanceof RuntimeException cause && cause != root) root = cause;
            // 带完整堆栈：根因是 NPE 时 getMessage() 为 null，只打一行等于什么都没说
            LOG.error("公开库 schema 引导失败，启动中止（数据功能不可用）: {}", root.getMessage(), e);
            LOG.error("可执行动作：1) 检查磁盘剩余空间（迁移需要临时写 WAL）；"
                + "2) 确认没有旧进程仍占用 quote.db（关闭后重试）；"
                + "3) 确认数据根可写、文件未被其它工具锁住：{}",
                StoragePaths.data());
            System.exit(2);
        }

        // 渠道限流**唯一来源**：整张表一次注册（各客户端不再各自 register）
        try {
            com.jujin.agent.market.client.ChannelPolicies.registerAll(app.get(SymbolSource.class));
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
        LOG.info("  LLM: global key {}（账户级配置按请求生效）",
            llmKey != null && !llmKey.isBlank() ? "configured" : "absent");
        LOG.info("  Setup: http://localhost:{}/setup", port);
        // 轮数可配置（DIAGNOSIS_DEBATE_ROUNDS / DIAGNOSIS_RISK_ROUNDS），但启动时看不到 →
        // 调参得翻代码。打出来，运维与实验都能当场确认当前值。
        // 一次性：把混在公开库里的账户私有表搬进账户库（幂等；失败不阻塞启动）
        try {
            var ledgerStore = app.get(com.jujin.agent.ledger.AttributionStore.class);
            var pubDb = app.get(com.jujin.freeway.db.Database.class);
            com.jujin.agent.ledger.LegacyAccountMigration.run(
                pubDb, ledgerStore, com.jujin.agent.ledger.AttributionStore.DEFAULT_ACCOUNT);
        } catch (RuntimeException e) {
            LOG.warn("存量账户数据迁移跳过: {}", e.getMessage());
        }
        LOG.info("  debate rounds: {} / risk rounds: {}",
            symbols.resolve("DIAGNOSIS_DEBATE_ROUNDS",
                String.valueOf(com.jujin.agent.assess.core.KEY.DEFAULT_DEBATE_ROUNDS)),
            symbols.resolve("DIAGNOSIS_RISK_ROUNDS",
                String.valueOf(com.jujin.agent.assess.core.KEY.DEFAULT_RISK_ROUNDS)));

        // 主线程永久保持（join 自身 = 永不返回）：修复 main 返回后 JVM 因
        // 无非守护线程静默退出——表现为服务运行一段时间后进程消失（回填、
        // 异步任务被中断）。SIGTERM/shutdown hook 仍正常触发。
        Thread.currentThread().join();
    }

    private static void writePid(long pid) {
        try { Files.writeString(pidFile(), String.valueOf(pid)); }
        catch (Exception e) {
            LOG.warn("Failed to write PID file: {}", e.getMessage());
        }
    }
}
