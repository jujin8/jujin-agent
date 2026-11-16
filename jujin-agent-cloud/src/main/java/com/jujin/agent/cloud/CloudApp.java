package com.jujin.agent.cloud;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.registration.RegistrationModule;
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
 * freeway-cloud 的 RegistrationModule，并通过反射加载 freeway-ext 的
 * FleetModule（2.0 起 Fleet 客户端从 freeway-cloud 移到 freeway-ext），
 * 成为可注册/可发现的多副本实例。BFF 通过 {@code /internal/v1/*} 调用，
 * Postgres/对象存储适配器在端口绑定层替换。
 */
public final class CloudApp {

    private CloudApp() {}

    public static void main(String[] args) throws Exception {
        System.setProperty("agent.profile", "cloud");
        bridgeEnv("JJ_CLOUD_JWT_SECRET", "agent.cloud.jwt-secret");
        bridgeEnv("JJ_CLOUD_JWT_AUDIENCE", "agent.cloud.jwt-audience");
        bridgeEnv("JJ_CLOUD_JWT_ISSUER", "agent.cloud.jwt-issuer");
        bridgeEnv("JJ_CLOUD_REGISTRY_NODES", "freeway.fleet.nodes");
        bridgeEnv("JJ_CLOUD_REGISTRY_TOKEN", "freeway.fleet.token");
        bridgeEnv("JJ_CLOUD_REGISTRY_SERVICE_ID", "freeway.cloud.registry.service-id");
        bridgeEnv(CloudPostgresConfig.ENV_URL, CloudPostgresConfig.URL);
        bridgeEnv(CloudPostgresConfig.ENV_USERNAME, CloudPostgresConfig.USERNAME);
        bridgeEnv(CloudPostgresConfig.ENV_PASSWORD, CloudPostgresConfig.PASSWORD);

        var app = FreewayApp.create(modules())
            .config(AgentConfigLoader.load(CloudApp.class.getClassLoader(), args))
            .start();

        // cloud 也需要跑用户定时任务。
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
            // 2.0 正式版把 Fleet 客户端移出 freeway-cloud：必须显式提供
            // freeway-ext 的 FleetModule，否则宁可启动失败，也不静默变成单实例。
            modules.add(new com.jujin.freeway.cloud.CloudModule());
            modules.add(new RegistrationModule());
            modules.add(fleetModule());
        }
        return modules.toArray(ModuleEx[]::new);
    }

    /** 是否配置了 freeway 注册节点；未配置时保持单实例/进程内行为。 */
    private static boolean registryConfigured() {
        String nodes = System.getProperty("freeway.fleet.nodes");
        if (nodes == null || nodes.isBlank()) {
            nodes = System.getenv("FREEWAY_CLOUD_REGISTRY_NODES");
        }
        return nodes != null && !nodes.isBlank();
    }

    /**
     * freeway-ext 的 Fleet 客户端不能成为本仓编译期依赖（它不是 Central
     * 发布的 freeway-core 模块）。配置了注册节点却缺少该 jar 时明确失败。
     */
    private static ModuleEx fleetModule() {
        try {
            Class<?> type = Class.forName("com.jujin.freeway.fleet.FleetModule");
            return (ModuleEx) type.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                "JJ_CLOUD_REGISTRY_NODES 已配置，但 classpath 缺少 freeway-ext 的 "
                    + "freeway-fleet/FleetModule；请加入 freeway-ext 2.0.0 的 "
                    + "freeway-fleet jar，或清空注册节点以单实例运行", e);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法实例化 freeway-ext FleetModule: "
                + e.getMessage(), e);
        }
    }

    private static void bridgeEnv(String env, String property) {
        if (System.getProperty(property) == null) {
            String value = System.getenv(env);
            if (value != null && !value.isBlank()) System.setProperty(property, value);
        }
    }
}
