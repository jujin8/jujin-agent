package com.jujin.agent.cloud;

import com.jujin.agent.llm.LlmCredentialSource;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.cloud.http.CloudInternalHttpModule;
import com.jujin.agent.http.WebSupportModule;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BFF → Agent 的交付契约守卫。
 *
 * <p>BFF 是同级仓库，不能通过 Maven 依赖把两侧的路由表绑在一起；这里至少把
 * BFF 实际调用的 Agent 路径、SSE 入口和账单对账入口钉在 cloud 模块的测试里。
 * 改动这些路径必须同步 jujin-bff 的 {@code ChatProxyHandler}。
 */
class CloudBffContractTest {

    @Test
    void registersTheBffFacingInternalRoutes() {
        var support = new WebSupportModule();
        var internal = new CloudInternalHttpModule(support.llmRoutes());
        try (var container = Freeway.create(binder -> {
            binder.bind(HostProfile.class).to(c -> HostProfile.cloud());
            binder.bind(LlmCredentialSource.class).to(x -> account -> null);
            support.bind(binder);
            internal.bind(binder);
        })) {
            Set<String> paths = container.extension(Route.class).all().stream()
                .map(Route::path)
                .collect(Collectors.toSet());

            // ChatProxyHandler 的固定入口。
            assertTrue(paths.contains("/internal/v1/chat/stream"));
            // BillReconciliationService / ChatProxyHandler.reconcile 的固定入口。
            assertTrue(paths.contains("/internal/v1/billing/turns/{sessionId}/{turnId}"));
            // BFF 不能调用 local API；internal API 模块不应带上任何 /api 路由。
            assertFalse(paths.stream().anyMatch(p -> p.startsWith("/api/")));
            assertTrue(support.llmRoutes().paths().contains("/internal/v1/chat/stream"),
                "BFF SSE 入口必须经过 LLM 门控");
        }
    }
}
