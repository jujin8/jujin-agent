package com.jujin.agent.cloud;

import com.jujin.agent.cloud.config.CloudPostgresConfig;

import java.io.InputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;

/** cloud/DB 测试的统一 PostgreSQL 连接配置：环境变量 > 系统属性 > 测试资源文件。 */
public final class PostgresTestSupport {

    private static final Properties DEFAULTS = load();
    private static final String SCHEMA = "cloud_test_" + ProcessHandle.current().pid()
        + "_" + UUID.randomUUID().toString().substring(0, 8);

    static {
        Runtime.getRuntime().addShutdownHook(
            new Thread(PostgresTestSupport::dropSchema, "cloud-test-schema-cleanup"));
    }

    private PostgresTestSupport() {}

    /** 每次测试使用全新 schema，避免测试数据、归档和迁移互相污染。 */
    public static synchronized void configure() {
        String base = resolve("JJ_TEST_POSTGRES_URL", CloudPostgresConfig.ENV_URL,
            CloudPostgresConfig.URL);
        String user = resolve("JJ_TEST_POSTGRES_USERNAME", CloudPostgresConfig.ENV_USERNAME,
            CloudPostgresConfig.USERNAME);
        String password = resolve("JJ_TEST_POSTGRES_PASSWORD", CloudPostgresConfig.ENV_PASSWORD,
            CloudPostgresConfig.PASSWORD);
        if (base == null || base.isBlank()) {
            System.setProperty(CloudPostgresConfig.URL, "");
        } else {
            recreateSchema(base, user, password);
            String separator = base.contains("?") ? "&" : "?";
            System.setProperty(CloudPostgresConfig.URL,
                base + separator + "currentSchema=" + SCHEMA);
        }
        System.setProperty(CloudPostgresConfig.USERNAME, user);
        System.setProperty(CloudPostgresConfig.PASSWORD, password);
    }

    private static void recreateSchema(String base, String user, String password) {
        try (Connection c = DriverManager.getConnection(base, user, password)) {
            c.setAutoCommit(true);
            try (Statement s = c.createStatement()) {
                s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
                s.execute("CREATE SCHEMA " + SCHEMA);
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法创建 Cloud PostgreSQL 测试 schema", e);
        }
    }

    private static void dropSchema() {
        String base = resolve("JJ_TEST_POSTGRES_URL", CloudPostgresConfig.ENV_URL,
            CloudPostgresConfig.URL);
        if (base == null || base.isBlank()) return;
        try (Connection c = DriverManager.getConnection(base,
                resolve("JJ_TEST_POSTGRES_USERNAME", CloudPostgresConfig.ENV_USERNAME,
                    CloudPostgresConfig.USERNAME),
                resolve("JJ_TEST_POSTGRES_PASSWORD", CloudPostgresConfig.ENV_PASSWORD,
                    CloudPostgresConfig.PASSWORD));
             Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {
            // 测试 JVM 退出阶段不再掩盖主结果
        }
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
