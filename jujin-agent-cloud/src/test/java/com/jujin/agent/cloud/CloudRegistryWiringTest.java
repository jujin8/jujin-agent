package com.jujin.agent.cloud;

import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.discovery.ServiceRegistry;
import com.jujin.freeway.cloud.registration.RegistrationModule;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cloud 多副本接线（freeway 2.0 正式版）：RegistrationModule 能把本实例注册出去。
 *
 * <p>2.0 起 Fleet 客户端移到 freeway-ext；本仓不硬依赖未发布的 ext 包，
 * 所以这里用内存 ServiceRegistry 夹具验证 **freeway-cloud 的注册生命周期**，
 * 而不是模拟 Fleet 的 HTTP 协议。
 */
class CloudRegistryWiringTest {

    @AfterEach
    void cleanup() {
        System.clearProperty("freeway.http.server.port");
        System.clearProperty("freeway.cloud.registry.service-id");
    }

    private static final class FixtureRegistry implements ServiceRegistry {
        final CopyOnWriteArrayList<ServiceInstance> registered = new CopyOnWriteArrayList<>();
        final CountDownLatch registeredLatch = new CountDownLatch(1);
        final CountDownLatch unregisteredLatch = new CountDownLatch(1);

        @Override public void register(ServiceInstance instance) {
            registered.add(instance);
            registeredLatch.countDown();
        }

        @Override public boolean renew(String serviceId, String instanceId) {
            return registered.stream().anyMatch(i -> i.serviceId().equals(serviceId)
                && i.instanceId().equals(instanceId));
        }

        @Override public void unregister(ServiceInstance instance) {
            registered.remove(instance);
            unregisteredLatch.countDown();
        }
    }

    private static ModuleEx registryModule(FixtureRegistry registry) {
        return new ModuleEx() {
            @Override public void bind(Binder b) {
                b.bind(ServiceRegistry.class).to(container -> registry).primary();
            }
        };
    }

    @Test
    void registrationModuleRegistersAndUnregistersCloudInstance() throws Exception {
        var registry = new FixtureRegistry();
        System.setProperty("freeway.http.server.port", "0");
        System.setProperty("freeway.cloud.registry.service-id", "jujin-agent-cloud");
        var app = FreewayApp.create(
                new com.jujin.freeway.cloud.CloudModule(),
                new RegistrationModule(),
                registryModule(registry),
                new com.jujin.freeway.http.HttpModule())
            .autoDiscovery(false)
            .shutdownHook(false)
            .start();
        try {
            assertTrue(registry.registeredLatch.await(5, TimeUnit.SECONDS),
                "cloud 启动后没有向 ServiceRegistry 注册实例");
            assertEquals(1, registry.registered.size());
            var instance = registry.registered.get(0);
            assertEquals("jujin-agent-cloud", instance.serviceId());
            assertFalse(instance.instanceId().isBlank());
            assertTrue(instance.endpoint().port() > 0);
        } finally {
            app.close();
        }
        assertTrue(registry.unregisteredLatch.await(5, TimeUnit.SECONDS),
            "关闭时没有注销实例");
        assertTrue(registry.registered.isEmpty());
    }
}
