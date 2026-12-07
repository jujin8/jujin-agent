package com.jujin.agent.cloud;

import com.jujin.agent.cloud.config.CloudPostgresConfig;

import java.io.InputStream;
import java.util.Properties;

/** cloud/DB 测试的统一 PostgreSQL 连接配置：环境变量 > 系统属性 > 测试资源文件。 */
public final class PostgresTestSupport {

    private static final Properties DEFAULTS = load();

    private PostgresTestSupport() {}

    /** 把解析后的连接配置写入系统属性（CloudDatabase 从 SymbolSource 读取）。 */
    public static void configure() {
        System.setProperty(CloudPostgresConfig.URL,
            resolve("JJ_TEST_POSTGRES_URL", CloudPostgresConfig.ENV_URL, CloudPostgresConfig.URL));
        System.setProperty(CloudPostgresConfig.USERNAME,
            resolve("JJ_TEST_POSTGRES_USERNAME", CloudPostgresConfig.ENV_USERNAME,
                CloudPostgresConfig.USERNAME));
        System.setProperty(CloudPostgresConfig.PASSWORD,
            resolve("JJ_TEST_POSTGRES_PASSWORD", CloudPostgresConfig.ENV_PASSWORD,
                CloudPostgresConfig.PASSWORD));
    }

    public static void clear() {
        System.clearProperty(CloudPostgresConfig.URL);
        System.clearProperty(CloudPostgresConfig.USERNAME);
        System.clearProperty(CloudPostgresConfig.PASSWORD);
    }

    private static String resolve(String testEnv, String cloudEnv, String key) {
        for (String env : new String[]{testEnv, cloudEnv}) {
            String value = System.getenv(env);
            if (value != null && !value.isBlank()) return value;
        }
        String value = System.getProperty(key);
        if (value != null && !value.isBlank()) return value;
        return DEFAULTS.getProperty(key, "");
    }

    private static Properties load() {
        var properties = new Properties();
        try (InputStream in = PostgresTestSupport.class.getResourceAsStream(
            "/postgres-test.properties")) {
            if (in != null) properties.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("无法加载 postgres-test.properties", e);
        }
        return properties;
    }
}
