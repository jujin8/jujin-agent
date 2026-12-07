package com.jujin.agent.cloud.config;


/** cloud PostgreSQL 连接配置键的唯一来源；测试/入口/适配器都引用这里。 */
public final class CloudPostgresConfig {

    public static final String URL = "agent.cloud.postgres.url";
    public static final String USERNAME = "agent.cloud.postgres.username";
    public static final String PASSWORD = "agent.cloud.postgres.password";
    public static final String POOL_MAX = "agent.cloud.postgres.pool.max-size";
    public static final String POOL_MIN = "agent.cloud.postgres.pool.min-idle";
    public static final String POOL_TIMEOUT = "agent.cloud.postgres.pool.connection-timeout";

    public static final String ENV_URL = "JJ_CLOUD_POSTGRES_URL";
    public static final String ENV_USERNAME = "JJ_CLOUD_POSTGRES_USERNAME";
    public static final String ENV_PASSWORD = "JJ_CLOUD_POSTGRES_PASSWORD";

    private CloudPostgresConfig() {}
}
