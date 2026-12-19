package com.jujin.agent.app;

import com.jujin.agent.config.AgentConfigLoader;
import com.jujin.freeway.boot.FreewayApp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **启动守卫**：真的把应用启起来。
 *
 * <h2>为什么必须启动一次</h2>
 * 单测是直接 {@code new Handler(...)} 的 —— 永远不走 DI、不走启动钩子。于是这一类错误
 * {@code mvn verify} 全绿、一启动就崩：
 * <ul>
 *   <li>同一参数上又写 {@code @Inject} 又写 {@code @Symbol}
 *       （{@code Cannot combine service injection and @Symbol}）；</li>
 *   <li>依赖没绑定 / 有两份候选；</li>
 *   <li>钩子顺序声明错（{@code Extension.validateOrdering} 启动即失败）。</li>
 * </ul>
 * 2026-11-10 一天之内踩了两次：给 {@code ListSessions} 加 {@code @Symbol} 时多写了个
 * {@code @Inject}（容器起不来）；改完没重新打包在跑旧包（两次"验证"其实都验的旧代码）。
 * 两次都是 {@code mvn verify} 全绿。
 *
 * <h2>怎么做到跑得起又快又离线</h2>
 * <ul>
 *   <li>{@code freeway.data.warmup.skip=true} —— 冻结数据模式，跳过一切采集（否则要联网几十秒）；</li>
 *   <li>端口用临时探测出来的空闲端口，避免和本机 8080/8081 撞；</li>
 *   <li>数据目录由 surefire 的 {@code JJ_HOME/JJ_DATA} 指到 {@code target/}，不碰真实家目录；</li>
 *   <li>{@code shutdownHook(false)} + 测试里 close，不往 JVM 挂钩子。</li>
 * </ul>
 */
class ContainerWiringTest {

    private static final List<String> SYS_PROPS = List.of(
        "freeway.http.server.port", "freeway.data.warmup.skip",
        "LLM_ANALYST_TIMEOUT_SECONDS", "LLM_MAX_CONCURRENCY");

    @AfterEach
    void cleanup() {
        SYS_PROPS.forEach(System::clearProperty);
        com.jujin.agent.assess.analyst.AnalystBudgetConfig.reset();
        com.jujin.agent.llm.LlmClientDefault.configureGlobalConcurrency(null);
    }

    /**
     * 在家目录里埋一条 RUNNING 的 run（模拟上次进程崩溃时的残留）。
     *
     * @return 该 run 的 id，供启动后断言它被改写
     */
    private static com.jujin.agent.runtime.run.RunId seedLeftoverRun() throws Exception {
        var home = java.nio.file.Path.of(System.getenv().getOrDefault("JJ_HOME", "target/test-home"));
        var dir = home.resolve(com.jujin.agent.config.StoragePaths.RUNTIME_RUNS);
        java.nio.file.Files.createDirectories(dir);
        var id = com.jujin.agent.runtime.run.RunId.of("r-leftover-" + Long.toString(
            System.nanoTime() % 1_000_000, 36));
        var now = java.time.Instant.now().toString();
        var json = "{\"id\":\"" + id.value() + "\",\"kind\":\"diagnosis.full\","
            + "\"accountId\":\"local\",\"title\":\"上次没跑完的深挖\",\"status\":\"RUNNING\","
            + "\"createdAt\":\"" + now + "\",\"startedAt\":\"" + now + "\",\"stepsDone\":3}";
        java.nio.file.Files.writeString(dir.resolve(id.value() + ".json"), json);
        return id;
    }

    private static int freePort() throws Exception {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void theApplicationBootsAndServes() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        // 静态全局配置必须由启动钩子从容器链初始化（不是 static 初始化读环境）
        System.setProperty("LLM_ANALYST_TIMEOUT_SECONDS", "123");
        System.setProperty("LLM_MAX_CONCURRENCY", "5");

        // 启动前埋一条"上次进程挂着时没跑完"的 run —— 用来验证启动钩子真的会改写它
        var leftover = seedLeftoverRun();

        var app = FreewayApp.create(
                new com.jujin.agent.local.AppModule(),
                new com.jujin.freeway.db.DbModule(),
                new com.jujin.agent.local.market.wiring.DataModule(),
                new com.jujin.agent.session.SessionModule(),
                new com.jujin.agent.analysis.AnalysisModule(),
                new com.jujin.agent.local.http.HttpModule(),
                new com.jujin.freeway.flow.FlowModule(),
                new com.jujin.freeway.http.metrics.MetricsModule(),
                new com.jujin.freeway.http.HttpModule())
            .config(AgentConfigLoader.load(ContainerWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();

        try {
            // 1) 关键 bean 装配成功（DI 错误在这里就会抛）
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnRunner.class));
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnFactory.class));
            assertNotNull(app.get(com.jujin.agent.runtime.context.DigestSupport.class));
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnQueue.class));
            // 对话执行体：它的构造 lambda 要解析账户/画像/记忆/时钟 —— 少一个绑定这里就炸，
            // 而线上表现是"每一轮都拿不到画像与记忆"（不报错，只是静默降级）
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnExecution.class));
            // 长期记忆的两半：存储（storage）与抽取器（abilities 调模型）
            assertNotNull(app.get(com.jujin.agent.storage.memory.AgentMemoryStore.class));
            assertNotNull(app.get(com.jujin.agent.assess.memory.MemoryExtractor.class));
            assertEquals(123, com.jujin.agent.assess.analyst.AnalystBudgetConfig.seconds(),
                "启动钩子必须从容器 SymbolSource 初始化分析师预算");
            assertEquals(5, com.jujin.agent.llm.LlmClientDefault.globalConcurrencyPermits(),
                "启动钩子必须从容器 SymbolSource 初始化 LLM 并发槽位");

            // 2) 真的在服务：列表接口能答（这也是 2026-11-10 出过事的那条路由）
            var resp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
                .send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode(), "启动后应能服务: " + resp.body());
            assertTrue(resp.body().contains("sessions"), resp.body());

            // 2b) freeway-http 的 MetricsModule 已绑定真实 Metrics：Prometheus /metrics 可读且有 HTTP 指标
            var metrics = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
                .send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, metrics.statusCode(), metrics.body());
            assertTrue(metrics.body().contains("freeway_http_requests_total"), metrics.body());

            // 3) 站点配方（用户配置）—— 列表接口要能答，且带来源字段（界面靠它决定能否编辑）
            var sites = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
                .send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sites"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sites.statusCode(), "站点列表应可读: " + sites.body());
            assertTrue(sites.body().contains("\"sites\""), sites.body());
            assertTrue(sites.body().contains("builtin"), "每条要带 source: " + sites.body());

            // 4) 长任务的 run 存储：装配可用 + **启动钩子把上次残留改写成 INTERRUPTED**
            var runs = app.get(com.jujin.agent.runtime.run.RunStore.class);
            assertNotNull(runs);

            var swept = runs.get(leftover).orElseThrow();
            assertEquals(com.jujin.agent.runtime.run.RunStatus.INTERRUPTED, swept.status(),
                "上次残留的 RUNNING 必须被启动钩子改写（否则界面上会出现\"进行中 3 天\"的 run）");
            assertNotNull(swept.error(), "中断也要写原因");

            // 5) 新的 run 能落盘、能读回、能到终态
            var fresh = runs.create("diagnosis.full", "local", "验收用 run");
            assertEquals(com.jujin.agent.runtime.run.RunStatus.QUEUED, fresh.status());
            runs.markRunning(fresh.id());
            runs.finish(fresh.id(), com.jujin.agent.runtime.run.RunStatus.SUCCEEDED, "结论：BUY", null);
            assertEquals(com.jujin.agent.runtime.run.RunStatus.SUCCEEDED,
                runs.get(fresh.id()).orElseThrow().status());

            // 6) 工具面接上了：长任务统一入口能拿到 RunStore（说明深挖查询注入成功）
            var ability = app.get(com.jujin.agent.abilities.backtest.BacktestAbility.class);
            var toolNames = ability.toolsFor(new com.jujin.agent.runtime.tool.AbilityContext(
                    "local", "本地账户", "CN",
                    com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP))
                .stream().map(com.jujin.agent.runtime.tool.Tool::name).toList();
            assertTrue(toolNames.contains("get_task_status"), "工具清单应含 get_task_status: " + toolNames);
            assertTrue(toolNames.contains("get_task_result"),
                "工具清单应含 get_task_result（全文分页）: " + toolNames);
        } finally {
            app.close();
        }
    }

    // ── 静态规则：一次报完所有装配问题 ──────────────────────────

    /**
     * 扫一遍能静态判断的装配问题，**一次报全**。
     *
     * <p>为什么合并成一条：分开报的时候，修完一个再跑一次才发现下一个 —— 而这几条
     * 都是"启动才崩"的问题，本该在一次里说完。
     *
     * <p>两类问题的严重性不同，所以处理不同：
     * <ul>
     *   <li><b>{@code @Inject} + {@code @Symbol} 混用 → 直接失败</b>：容器必崩，没有第二次机会；</li>
     *   <li><b>jar 比源码旧 → 只告警</b>：{@code mvn verify} 的顺序是 {@code test → package}，
     *       测试跑在打包之前 —— 在测试里把它判红，**每一次正常开发都会被自己拦住**。
     *       真正的闸门在启动时（{@link com.jujin.agent.local.BuildFreshness#enforce}）：
     *       跑旧包直接起不来。这里是提前提醒，不是拦截。</li>
     * </ul>
     */
    @Test
    void noStaticAssemblyProblems() throws Exception {
        var root = repoRoot();
        var injectSymbol = injectSymbolMisuse(root);
        // 必须**指定具体产物**：测试 JVM 自己的 code source 是 target/classes，
        // 拿它去查永远"不是 jar"，等于没查（第一版就是这个问题）
        var appJar = root.resolve("jujin-local-app/target/jujin-agent.jar");
        var hasJar = java.nio.file.Files.isRegularFile(appJar);
        var freshness = hasJar
            ? com.jujin.agent.local.BuildFreshness.check(appJar)
            : new com.jujin.agent.local.BuildFreshness.Result(false, null, java.util.List.of());

        // 报告块：即使全绿也打出来，让人知道这次扫了什么
        var report = new StringBuilder("\n=== 装配静态检查 ===\n");
        report.append("  @Inject/@Symbol 混用: ")
            .append(injectSymbol.isEmpty() ? "无" : injectSymbol.size() + " 处").append('\n');
        report.append("  jar 新鲜度: ")
            .append(!hasJar ? "未检查（还没有产物，本次构建会生成）"
                : !freshness.checked() ? "未检查（jar 不在源码树里）"
                : freshness.fresh() ? "与源码一致"
                : "比源码旧（" + freshness.newer().size() + " 个文件更新）")
            .append('\n');
        System.out.print(report);

        assertTrue(injectSymbol.isEmpty(),
            "同一参数上同时写了 @Inject 与 @Symbol —— 容器会拒绝启动"
                + "（Cannot combine service injection and @Symbol）：\n  "
                + String.join("\n  ", injectSymbol));

        // 只是提醒：这里判红会让每次"改完源码跑 verify"都失败（那时还没打包）
        if (freshness.checked() && !freshness.fresh()) {
            System.out.println("  ⚠ 启动守卫会拦下这个 jar：先 mvn -pl jujin-local/local-app -am package"
                + "（本次 verify 末尾会重新打包，忽略这条即可）");
        }
    }

    /** 同一参数上又 {@code @Inject} 又 {@code @Symbol} 的位置。 */
    private static java.util.List<String> injectSymbolMisuse(java.nio.file.Path root) throws Exception {
        var bad = new java.util.ArrayList<String>();
        try (var paths = java.nio.file.Files.walk(root)) {
            for (var p : paths.filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().contains("/src/main/java/")).toList()) {
                var lines = java.nio.file.Files.readAllLines(p);
                for (int i = 0; i < lines.size(); i++) {
                    var line = lines.get(i);
                    int comment = line.indexOf("//");
                    var code = comment >= 0 ? line.substring(0, comment) : line;
                    // 必须按正则匹配**全限定写法**：坑就埋在全限定那一次
                    // （{@code @com.jujin.freeway.ioc.annotation.Symbol}），
                    // 用 contains("@Symbol") 会漏掉它 —— 第一版就是这么漏的。
                    if (INJECT.matcher(code).find() && SYMBOL.matcher(code).find()) {
                        bad.add(root.relativize(p) + ":" + (i + 1) + "  " + code.strip());
                    }
                }
            }
        }
        return bad;
    }

    private static final java.util.regex.Pattern INJECT =
        java.util.regex.Pattern.compile("@(\\w+\\.)*Inject\\b");
    private static final java.util.regex.Pattern SYMBOL =
        java.util.regex.Pattern.compile("@(\\w+\\.)*Symbol\\b");

    /** 从模块目录往上找到仓库根（有 docs/ 的那层）。 */
    private static java.nio.file.Path repoRoot() {
        var base = java.nio.file.Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        for (var p = base; p != null; p = p.getParent()) {
            if (java.nio.file.Files.isDirectory(p.resolve("docs"))) return p;
        }
        return base;
    }

    // ── 启动守卫：jar 陈旧时必须拦下来 ──────────────────────────

    /**
     * 模拟"改了源码但没重新打包"：jar 比源码旧 → 拦住。
     *
     * <p>为什么这条逻辑放在**启动时**而不是 mvn verify 里：verify 的顺序是
     * {@code test → package}，测试跑在打包之前 —— 在测试里比"jar 比源码旧"永远成立，
     * 正常开发会被自己判红；而跳过它又正好漏掉真实的危险场景。
     * 真正能判断的时刻是"准备跑这个 jar"的那一刻。
     *
     * <p>这里直接调检查逻辑（不真启进程），因为它就是启动时那一步做的事。
     */
    @Test
    void staleJarIsRejectedAtStartup(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        // 造一个"仓库"：jar 比源码旧 1 分钟
        var app = java.nio.file.Files.createDirectories(
            dir.resolve("jujin-local/local-app/src/main/java/com/jujin/agent"));
        var jar = dir.resolve("jujin-local-app/target/jujin-agent.jar");
        java.nio.file.Files.createDirectories(jar.getParent());
        java.nio.file.Files.writeString(jar, "fake");
        var src = java.nio.file.Files.writeString(app.resolve("Foo.java"), "class Foo {}");
        java.nio.file.Files.setLastModifiedTime(jar,
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        java.nio.file.Files.setLastModifiedTime(src,
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));

        var r = com.jujin.agent.local.BuildFreshness.check(jar);
        assertTrue(r.checked(), "在源码树里的 jar 应当被检查");
        assertFalse(r.fresh(), "jar 比源码旧却没报");
        assertTrue(r.newer().stream().anyMatch(p -> p.toString().endsWith("Foo.java")),
            "要点名是哪个源文件比 jar 新: " + r.newer());

        // 默认 error：直接抛，**起不来**
        var t = assertThrows(IllegalStateException.class,
            () -> com.jujin.agent.local.BuildFreshness.enforce("error", m -> { }, jar));
        assertTrue(t.getMessage().contains("比源码旧"), t.getMessage());
        assertTrue(t.getMessage().contains("package"), "要告诉用户重新打包: " + t.getMessage());

        // warn：放行但要说
        var warned = new java.util.ArrayList<String>();
        assertDoesNotThrow(() -> com.jujin.agent.local.BuildFreshness.enforce("warn", warned::add, jar));
        assertEquals(1, warned.size());
    }

    /** 源码没有更新时不打扰（这是绝大多数启动的情况）。 */
    @Test
    void freshJarPassesSilently(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var app = java.nio.file.Files.createDirectories(
            dir.resolve("jujin-local/local-app/src/main/java/com/jujin/agent"));
        var jar = dir.resolve("jujin-local-app/target/jujin-agent.jar");
        java.nio.file.Files.createDirectories(jar.getParent());
        java.nio.file.Files.writeString(jar, "fake");
        var src = java.nio.file.Files.writeString(app.resolve("Foo.java"), "class Foo {}");
        java.nio.file.Files.setLastModifiedTime(src,
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000));

        var r = com.jujin.agent.local.BuildFreshness.check(jar);
        assertTrue(r.checked());
        assertTrue(r.fresh(), "源码没动过，不该报旧: " + r.newer());
        assertDoesNotThrow(() -> com.jujin.agent.local.BuildFreshness.enforce("error", m -> { }, jar));
    }

    /** 部署产物（旁边没有源码树）不检查 —— 生产环境不该被这条拦住。 */
    @Test
    void jarOutsideASourceTreeIsNotChecked(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var jar = dir.resolve("jujin-agent.jar");
        java.nio.file.Files.writeString(jar, "fake");
        var r = com.jujin.agent.local.BuildFreshness.check(jar);
        assertFalse(r.checked(), "没有源码树就不该检查");
        assertTrue(r.fresh());
    }
}
