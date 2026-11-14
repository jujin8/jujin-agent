package com.jujin.agent.cloud;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.discovery.registry.FleetRegistryModule;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * cloud profile 的启动入口 —— 与 local 共用业务装配，身份层换成内部 JWT。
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
 * <p>单实例直接启动；配置 {@code JJ_CLOUD_REGISTRY_NODES} 时额外加载
 * freeway-cloud 与 FleetRegistryModule，成为可注册/可发现的多副本实例。
 * BFF 通过 {@code /internal/v1/*} 调用，Postgres/对象存储适配器在端口绑定层替换。
 */
public final class CloudApp {

    private CloudApp() {}

    public static void main(String[] args) throws Exception {
        System.setProperty("agent.profile", "cloud");
        bridgeEnv("JJ_CLOUD_JWT_SECRET", "agent.cloud.jwt-secret");
        bridgeEnv("JJ_CLOUD_JWT_AUDIENCE", "agent.cloud.jwt-audience");
        bridgeEnv("JJ_CLOUD_JWT_ISSUER", "agent.cloud.jwt-issuer");
        bridgeEnv("JJ_BFF_URL", "agent.cloud.bff.url");
        bridgeEnv("JJ_BFF_INTERNAL_KEY", "agent.cloud.bff.internal-key");
        bridgeEnv("JJ_CLOUD_REGISTRY_NODES", "freeway.cloud.registry.nodes");
        bridgeEnv("JJ_CLOUD_REGISTRY_TOKEN", "freeway.cloud.registry.token");
        bridgeEnv("JJ_CLOUD_REGISTRY_SERVICE_ID", "freeway.cloud.registry.service-id");
        bridgeEnv(CloudPostgresConfig.ENV_URL, CloudPostgresConfig.URL);
        bridgeEnv(CloudPostgresConfig.ENV_USERNAME, CloudPostgresConfig.USERNAME);
        bridgeEnv(CloudPostgresConfig.ENV_PASSWORD, CloudPostgresConfig.PASSWORD);

        var app = FreewayApp.create(modules())
            .config(AgentConfigLoader.load(CloudApp.class.getClassLoader(), args))
            .start();

        // cloud 也需要跑用户定时任务；无请求上下文时 GatewayTokenRegistry
        // 通过 AgentCloudModule 安装的 BFF fetcher 换 token。
        try {
            app.get(com.jujin.agent.scheduler.ScheduleLoop.class).start();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(CloudApp.class)
                .warn("cloud 定时任务循环启动失败: {}", e.getMessage());
        }

        org.slf4j.LoggerFactory.getLogger(CloudApp.class)
            .info("cloud profile 已启动（内部 JWT 鉴权；BFF 入口 /internal/v1/*）");
    }

    /** 组合根的唯一声明：单实例与注册中心模式只差后面两个模块。 */
    static ModuleEx[] modules() {
        var modules = new java.util.ArrayList<ModuleEx>();
        modules.add(new AgentCloudModule());
        modules.add(new DbModule());
        modules.add(new DataModule());
        modules.add(new SessionModule());
        modules.add(new AnalysisModule());
        modules.add(new com.jujin.agent.web.HttpModule());
        modules.add(new FlowModule());
        modules.add(new com.jujin.freeway.http.HttpModule());
        if (registryConfigured()) {
            // 只有配置了注册节点才启用 freeway-cloud；单实例部署保持零依赖。
            // FleetRegistryModule 要求 freeway.cloud.registry.nodes 非空，
            // 无条件安装会让未配注册中心的本地/测试启动直接失败。
            modules.add(new com.jujin.freeway.cloud.CloudModule());
            modules.add(new FleetRegistryModule());
        }
        return modules.toArray(ModuleEx[]::new);
    }

    /** 是否配置了 freeway 注册节点；未配置时保持单实例/进程内行为。 */
    private static boolean registryConfigured() {
        String nodes = System.getProperty("freeway.cloud.registry.nodes");
        if (nodes == null || nodes.isBlank()) {
            nodes = System.getenv("FREEWAY_CLOUD_REGISTRY_NODES");
        }
        return nodes != null && !nodes.isBlank();
    }

    private static void bridgeEnv(String env, String property) {
        if (System.getProperty(property) == null) {
            String value = System.getenv(env);
            if (value != null && !value.isBlank()) System.setProperty(property, value);
        }
    }
}
