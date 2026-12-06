package com.jujin.agent.cloud;

import com.jujin.agent.abilities.diagnosis.DiagnosisRunService;
import com.jujin.agent.quant.backtest.BacktestJobService;
import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresRunJobQueue;
import com.jujin.agent.cloud.runner.CloudJobRunner;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.session.SessionModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cloud 入口的启动守卫：内部路由必须经过 CloudAuthFilter，且同一套 handler 能正常服务。
 *
 * <p>这是“cloud 入口能装配”的最低证据；不是 Postgres/多副本测试。
 */
class CloudEntryWiringTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final List<String> SYS_PROPS = List.of(
        "freeway.http.server.port", "freeway.data.warmup.skip",
        "agent.cloud.jwt-secret", "agent.cloud.jwt-audience", "agent.profile",
        "agent.cloud.run-worker.enabled",
        "agent.cloud.postgres.url", "agent.cloud.postgres.username", "agent.cloud.postgres.password");
    @AfterEach
    void cleanup() {
        SYS_PROPS.forEach(System::clearProperty);
        PostgresTestSupport.clear();
    }

    private static int freePort() throws Exception {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static String token() throws Exception {
        String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = b64(JsonUtils.toJson(Map.of(
            "aud", "jujin-agent", "sub", "user_1", "account_id", "local",
            "exp", System.currentTimeMillis() / 1000 + 60, "request_id", "req-entry")));
        String input = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + b64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Test
    void runnerDoesNotExposeBffInternalRoutes() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        // Worker 不接收 BFF 请求：不提供 JWT secret 也必须能启动。
        System.setProperty("agent.profile", "cloud");
        // 该测试只验证路由面，不启动真实 durable 消费循环。
        System.setProperty("agent.cloud.run-worker.enabled", "false");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudRunnerApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();
        try {
            // 即使消费循环被测试关闭，也必须能解析全部 CloudJobHandler 依赖。
            assertNotNull(app.get(CloudJobRunner.class));
            // cloud 基础设施调度注册了 collect/weekly-collect，采集端口必须可解析。
            assertNotNull(app.get(com.jujin.agent.market.port.MarketCollectionPort.class));
            // 选股/板块/估值读端口不能回落到空实现。
            assertNotNull(app.get(com.jujin.agent.storage.port.SectorPerfPort.class));
            assertNotNull(app.get(com.jujin.agent.market.service.SectorRSPort.class));
            assertNotNull(app.get(com.jujin.agent.storage.port.MarketCapPort.class));
            assertNotNull(app.get(com.jujin.agent.storage.port.ValuationSnapshotPort.class));
            assertNotNull(app.get(com.jujin.agent.storage.port.DataQualityPort.class));
            assertNotNull(app.get(com.jujin.agent.storage.port.EventCoveragePort.class));
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/internal/v1/sessions"))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode(), response.body());
        } finally {
            app.close();
        }
    }

    @Test
    void clientApiServesCoreEndpoints() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();
        try {
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            for (String path : List.of(
                "/internal/v1/search?q=600",
                "/internal/v1/data/freshness?code=600519",
                "/internal/v1/data/stats?code=600519",
                "/internal/v1/sectors/trend",
                "/internal/v1/watchlist/CN",
                "/internal/v1/portfolio",
                "/internal/v1/profile",
                "/internal/v1/reports",
                "/internal/v1/backtest/results",
                "/internal/v1/schedules",
                "/internal/v1/abilities",
                "/internal/v1/metrics",
                "/internal/v1/dag",
                "/internal/v1/analysis/stats")) {
                var response = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                    .header("Authorization", "Bearer " + token())
                    .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                assertTrue(status == 200 || (path.endsWith("/profile") && status == 404),
                    path + " => " + status + " " + response.body());
            }
        } finally {
            app.close();
        }
    }

    @Test
    void cloudApiSubmitsDeepDiagnosisToDurableQueue() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();
        try {
            var service = app.get(DiagnosisRunService.class);
            var queue = app.get(PostgresRunJobQueue.class);
            var handle = service.submit("queue-api-" + System.nanoTime(), "600519", Market.CN, "value");
            try {
                var queued = queue.inspect(handle.id()).orElseThrow();
                assertEquals("PENDING", queued.asString("state"));
                assertTrue(queued.asString("payload").contains("600519"), queued.asString("payload"));
                assertEquals(0, queued.asInt("attempts"));
            } finally {
                // 这条测试只验证 API 入队，不让 PENDING 行污染后续 Worker 测试。
                app.get(CloudDatabase.class).db().execute(
                    "DELETE FROM cloud_run_job WHERE run_id = ?", handle.id().value());
            }
        } finally {
            app.close();
        }
    }

    @Test
    void cloudApiSubmitsPrecomputeToDurableQueue() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();
        FactorPrecomputeService precompute = null;
        JobStore.Job job = null;
        try {
            precompute = app.get(FactorPrecomputeService.class);
            job = precompute.submitAll("precompute-api-" + System.nanoTime(),
                java.time.LocalDate.parse("2026-11-01"),
                java.time.LocalDate.parse("2026-11-03"));
            var queued = app.get(PostgresRunJobQueue.class)
                .inspect(com.jujin.agent.runtime.run.RunId.of(job.id())).orElseThrow();
            assertEquals("PENDING", queued.asString("state"));
            assertEquals("precompute", queued.asString("kind"));
            assertEquals(JobStore.RUNNING, app.get(JobStore.class).get(job.id()).orElseThrow().state());
        } finally {
            if (precompute != null && job != null) {
                precompute.markFailedIfActive(job.id(), "test cleanup");
                app.get(CloudDatabase.class).db().execute(
                    "DELETE FROM cloud_run_job WHERE run_id = ?", job.id());
            }
            app.close();
        }
    }

    @Test
    void cloudApiSubmitsBacktestToDurableQueue() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();
        BacktestJobService jobs = null;
        String runId = null;
        try {
            jobs = app.get(BacktestJobService.class);
            var result = jobs.submit("bt-queue-" + System.nanoTime(),
                BacktestJobService.Request.basic("momentum",
                    java.time.LocalDate.parse("2024-01-02"),
                    java.time.LocalDate.parse("2024-03-01"), 100_000d),
                new BacktestJobService.Listener() { });
            assertInstanceOf(BacktestJobService.Accepted.class, result, result.toString());
            runId = ((BacktestJobService.Accepted) result).runId();

            var queue = app.get(PostgresRunJobQueue.class);
            var queued = queue.inspect(com.jujin.agent.runtime.run.RunId.of(runId)).orElseThrow();
            assertEquals("PENDING", queued.asString("state"));
            assertTrue(queued.asString("payload").contains("momentum"), queued.asString("payload"));
            assertEquals(JobStore.RUNNING, app.get(JobStore.class).get(runId).orElseThrow().state());
        } finally {
            if (jobs != null && runId != null) {
                jobs.markFailedIfActive(runId, "test cleanup");
                app.get(CloudDatabase.class).db().execute(
                    "DELETE FROM cloud_run_job WHERE run_id = ?", runId);
            }
            app.close();
        }
    }

    @Test
    void cloudEntryRequiresInternalTokenOnInternalRoutes() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        PostgresTestSupport.configure();

        var app = FreewayApp.create(CloudApp.modules())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();

        try {
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var base = "http://127.0.0.1:" + port;

            var noAuth = client.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/sessions"))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, noAuth.statusCode(), noAuth.body());
            assertTrue(noAuth.body().contains("UNAUTHORIZED"), noAuth.body());

            var authed = client.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/sessions"))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authed.statusCode(), authed.body());
            assertTrue(authed.body().contains("sessions"), authed.body());

            // cloud 只装配 internal API；local 的 /api/** 不应随 cloud 启动。
            var localOnly = client.send(HttpRequest.newBuilder(URI.create(base + "/api/analysis/history"))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, localOnly.statusCode(), localOnly.body());
        } finally {
            app.close();
        }
    }

}
