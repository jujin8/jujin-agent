package com.jujin.agent.cloud;

import com.jujin.agent.cloud.config.CloudPostgresConfig;

/**
 * cloud API/Worker 共享的启动前配置步骤。
 *
 * <p>环境变量桥接、profile 设置和公开数据根守卫必须发生在容器创建之前；
 * 把这些步骤收在一处，避免 API 与 Worker 两个入口各自漂移。
 */
public final class CloudStartup {

    private CloudStartup() {}

    public static void prepare() {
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
            com.jujin.agent.config.LegacyLayoutGuard.requireNoLegacyLayout(
                com.jujin.agent.config.StoragePaths.data());
        } catch (IllegalStateException e) {
            org.slf4j.LoggerFactory.getLogger(CloudStartup.class)
                .error("数据根布局不兼容，cloud 启动中止: {}", e.getMessage());
            System.exit(2);
        }
    }

    private static void bridgeEnv(String env, String property) {
        if (com.jujin.agent.app.BootstrapConfig.property(property) == null) {
            String value = com.jujin.agent.app.BootstrapConfig.env(env);
            if (value != null && !value.isBlank()) System.setProperty(property, value);
        }
    }
}
