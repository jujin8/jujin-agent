package com.jujin.agent.app;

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
 *   <li>数据目录由 surefire 的 {@code JJ_HOME/JJ_APP} 指到 {@code target/}，不碰真实家目录；</li>
 *   <li>{@code shutdownHook(false)} + 测试里 close，不往 JVM 挂钩子。</li>
 * </ul>
 */
class ContainerWiringTest {

    private static final List<String> SYS_PROPS = List.of(
        "freeway.http.server.port", "freeway.data.warmup.skip");

    @AfterEach
    void cleanup() {
        SYS_PROPS.forEach(System::clearProperty);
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

        var app = FreewayApp.create(
                new AppModule(),
                new com.jujin.freeway.db.DbModule(),
                new com.jujin.agent.data.DataModule(),
                new com.jujin.agent.analysis.AnalysisModule(),
                new com.jujin.agent.web.HttpModule(),
                new com.jujin.freeway.flow.FlowModule(),
                new com.jujin.freeway.http.HttpModule())
            .config(AgentConfigLoader.load(ContainerWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();

        try {
            // 1) 关键 bean 装配成功（DI 错误在这里就会抛）
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnRunner.class));
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnFactory.class));
            assertNotNull(app.get(com.jujin.agent.runtime.DigestSupport.class));
            assertNotNull(app.get(com.jujin.agent.harness.loop.TurnQueue.class));

            // 2) 真的在服务：列表接口能答（这也是 2026-11-10 出过事的那条路由）
            var resp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
                .send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode(), "启动后应能服务: " + resp.body());
            assertTrue(resp.body().contains("sessions"), resp.body());
        } finally {
            app.close();
        }
    }
}
