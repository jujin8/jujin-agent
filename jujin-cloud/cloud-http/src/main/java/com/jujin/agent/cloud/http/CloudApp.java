package com.jujin.agent.cloud.http;

import com.jujin.agent.cloud.module.CloudModules;
import com.jujin.agent.cloud.config.CloudStartup;
import com.jujin.agent.config.AgentConfigLoader;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * cloud profile 的启动入口 —— 与 local 共用业务装配，HTTP 只装配 BFF internal API，身份层换成内部 JWT。
 *
 * <p>部署前提（缺一即 fail-closed，不会回落到 local）：
 * <ul>
 *   <li>{@code agent.cloud.jwt-secret}（env {@code JJ_CLOUD_JWT_SECRET}），至少 32 字符；</li>
 *   <li>{@code agent.cloud.jwt-audience}，默认 {@code jujin-agent}；</li>
 *   <li>可选 {@code agent.cloud.jwt-issuer}，配置后强校验 {@code iss}；</li>
 *   <li>{@code agent.cloud.postgres.url}（env {@code JJ_CLOUD_POSTGRES_URL}）；
 *       username/password/pool 见 {@code CloudDatabase}。</li>
 * </ul>
 *
 * <p>部署形态是 **Nginx → BFF → Agent** 的固定拓扑：Nginx 负责入口/负载均衡，
 * BFF 通过 {@code BFF_AGENT_URL} 直连 Agent，不引入服务注册中心或 Fleet。
 * Agent 只加载 freeway-cloud 的通用能力，不启用动态注册/发现。
 * BFF 通过 {@code /internal/v1/*} 调用，Postgres/对象存储适配器在端口绑定层替换。
 */
public final class CloudApp {

    private CloudApp() {}

    public static void main(String[] args) throws Exception {
        CloudStartup.prepare();

        var app = FreewayApp.create(modules())
            .config(AgentConfigLoader.load(CloudApp.class.getClassLoader(), args))
            .start();

        org.slf4j.LoggerFactory.getLogger(CloudApp.class)
            .info("cloud API 已启动（内部 JWT 鉴权；BFF 入口 /internal/v1/*；长任务由 CloudRunner 处理）");
    }

    public static ModuleEx[] modules() {
        var composition = CloudModules.base(true);
        composition.modules().add(new com.jujin.agent.cloud.http.CloudInternalHttpModule(
            composition.webSupport().llmRoutes()));
        composition.modules().add(new com.jujin.agent.cloud.http.CloudClientHttpModule(
            composition.webSupport().llmRoutes()));
        return composition.array();
    }

}
