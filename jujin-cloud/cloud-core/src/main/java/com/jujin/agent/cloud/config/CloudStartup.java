package com.jujin.agent.cloud.config;

import com.jujin.agent.cloud.config.CloudPostgresConfig;

/**
 * cloud API 与 Runner 共享的启动前配置步骤。
 *
 * <p>环境变量桥接与 profile 设置必须发生在容器创建之前；
 * 把这些步骤收在一处，避免 API 与 Runner 两个入口各自漂移。
 * Cloud 不校验 local SQLite 布局。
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
    }

    private static void bridgeEnv(String env, String property) {
        if (com.jujin.agent.app.BootstrapConfig.property(property) == null) {
            String value = com.jujin.agent.app.BootstrapConfig.env(env);
            if (value != null && !value.isBlank()) System.setProperty(property, value);
        }
    }
}
