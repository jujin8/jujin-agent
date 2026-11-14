package com.jujin.agent.cloud;

import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.discovery.registry.FleetRegistryModule;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cloud 多副本的第一道接线：freeway CloudModule + FleetRegistryModule 能把本实例注册出去。
 *
 * <p>这里用最小注册节点桩，不启完整 agent/Postgres；完整的 cloud 入口仍由
 * {@link CloudEntryWiringTest} 覆盖。
 */
class CloudRegistryWiringTest {

    private HttpServer registry;

    @AfterEach
    void stop() {
        if (registry != null) registry.stop(0);
        System.clearProperty("freeway.http.server.port");
        System.clearProperty("freeway.cloud.registry.nodes");
        System.clearProperty("freeway.cloud.registry.service-id");
    }

    @Test
    void fleetRegistryRegistersCloudInstance() throws Exception {
        var registered = new CountDownLatch(1);
        var path = new AtomicReference<String>();
        registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        registry.createContext("/registry", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
            registered.countDown();
        });
        registry.start();

        System.setProperty("freeway.http.server.port", "0");
        System.setProperty("freeway.cloud.registry.nodes",
            "http://127.0.0.1:" + registry.getAddress().getPort());
        System.setProperty("freeway.cloud.registry.service-id", "jujin-agent-cloud");

        var app = FreewayApp.create(
                new com.jujin.freeway.cloud.CloudModule(),
                new FleetRegistryModule(),
                new com.jujin.freeway.http.HttpModule())
            .autoDiscovery(false)
            .shutdownHook(false)
            .start();
        try {
            assertTrue(registered.await(5, TimeUnit.SECONDS),
                "cloud 启动后没有向注册节点注册实例");
            assertTrue(path.get() != null && path.get().contains("/registry/services/"),
                "注册路径不对: " + path.get());
            assertTrue(path.get().contains("jujin-agent-cloud"), path.get());
        } finally {
            app.close();
        }
    }
}
