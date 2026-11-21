package com.jujin.agent.cloud;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.freeway.boot.FreewayApp;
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
 * <p>部署形态是 **Nginx → BFF → Agent** 的固定拓扑：Nginx 负责入口/负载均衡，
 * BFF 通过 {@code BFF_AGENT_URL} 直连 Agent，不引入服务注册中心或 Fleet。
 * Agent 只加载 freeway-cloud 的通用能力，不启用动态注册/发现。
 * BFF 通过 {@code /internal/v1/*} 调用，Postgres/对象存储适配器在端口绑定层替换。
 */
public final class CloudApp {

    private CloudApp() {}

    public static void main(String[] args) throws Exception {
        System.setProperty("agent.profile", "cloud");
        bridgeEnv("JJ_CLOUD_JWT_SECRET", "agent.cloud.jwt-secret");
        bridgeEnv("JJ_CLOUD_JWT_AUDIENCE", "agent.cloud.jwt-audience");
        bridgeEnv("JJ_CLOUD_JWT_ISSUER", "agent.cloud.jwt-issuer");
        bridgeEnv(CloudPostgresConfig.ENV_URL, CloudPostgresConfig.URL);
        bridgeEnv(CloudPostgresConfig.ENV_USERNAME, CloudPostgresConfig.USERNAME);
        bridgeEnv(CloudPostgresConfig.ENV_PASSWORD, CloudPostgresConfig.PASSWORD);

        // 四库布局与 local 共用同一公开数据根。旧 5 库数据根必须在容器创建前拒绝：
        // freeway 主库会按 freeway.db.url 立即建出空 reference.db，掩盖旧布局。
        try {
            com.jujin.agent.storage.db.LegacyLayoutGuard.requireNoLegacyLayout(
                com.jujin.agent.storage.StoragePaths.data());
        } catch (IllegalStateException e) {
            org.slf4j.LoggerFactory.getLogger(CloudApp.class)
                .error("数据根布局不兼容，cloud 启动中止: {}", e.getMessage());
            System.exit(2);
        }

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
        // Nginx → BFF → Agent 固定拓扑：只使用 freeway-cloud 的通用能力，
        // 不做注册/发现；BFF 侧由 BFF_AGENT_URL 固定 Agent 地址。
        modules.add(new com.jujin.freeway.cloud.CloudModule());
        modules.add(new com.jujin.freeway.http.HttpModule());
        return modules.toArray(ModuleEx[]::new);
    }


    private static void bridgeEnv(String env, String property) {
        if (com.jujin.agent.app.BootstrapConfig.property(property) == null) {
            String value = com.jujin.agent.app.BootstrapConfig.env(env);
            if (value != null && !value.isBlank()) System.setProperty(property, value);
        }
    }
}
