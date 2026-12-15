package com.jujin.bff;

import com.jujin.bff.storage.postgres.BffPostgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

/** BFF 集成测试 PostgreSQL 支持：独立 schema，测试间清空。 */
final class BffTestPg {

    private static final String SCHEMA = "bff_test_" + ProcessHandle.current().pid()
        + "_" + UUID.randomUUID().toString().substring(0, 8);
    private static final String BASE_URL = first(
        System.getenv("BFF_TEST_PG_URL"), System.getenv("JJ_TEST_POSTGRES_URL"));
    private static final String USER = first(
        System.getenv("BFF_TEST_PG_USER"), System.getenv("JJ_TEST_POSTGRES_USERNAME"), "dzb");
    private static final String PASSWORD = first(
        System.getenv("BFF_TEST_PG_PASSWORD"), System.getenv("JJ_TEST_POSTGRES_PASSWORD"), "");

    static {
        Runtime.getRuntime().addShutdownHook(
            new Thread(BffTestPg::dropSchema, "bff-test-schema-cleanup"));
    }

    private BffTestPg() {}

    static String schema() { return SCHEMA; }

    static boolean available() {
        if (BASE_URL == null || BASE_URL.isBlank()) return false;
        try (Connection ignored = DriverManager.getConnection(BASE_URL, USER, PASSWORD)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static void assume() {
        org.junit.jupiter.api.Assumptions.assumeTrue(available(),
            "需要 BFF_TEST_PG_URL/JJ_TEST_POSTGRES_URL 才运行 BFF PostgreSQL 集成测试");
    }

    static String user() { return USER; }
    static String password() { return PASSWORD; }

    static String url() {
        String separator = BASE_URL.contains("?") ? "&" : "?";
        return BASE_URL + separator + "currentSchema=" + SCHEMA;
    }

    static BffPostgres pg() throws Exception {
        ensureSchema();
        var pg = new BffPostgres(url(), USER, PASSWORD);
        pg.migrate();
        return pg;
    }

    static void clean() throws Exception {
        pg(); // 先执行迁移，确保表存在
        try (Connection c = DriverManager.getConnection(url(), USER, PASSWORD);
             Statement s = c.createStatement()) {
            s.execute("TRUNCATE bff_wallet, bff_wallet_tx, bff_bill, bff_topup, " +
                "bff_user, bff_refresh_token, bff_login_rate, bff_payment_event, " +
                "bff_payment_event_archive CASCADE");
        }
    }

    private static synchronized void dropSchema() {
        try (Connection c = DriverManager.getConnection(BASE_URL, USER, PASSWORD);
             Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {
            // 测试 JVM 退出阶段不再掩盖主结果
        }
    }

    private static synchronized void ensureSchema() throws Exception {
        try (Connection c = DriverManager.getConnection(BASE_URL, USER, PASSWORD);
             Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        }
    }

    private static String first(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return null;
    }
}
