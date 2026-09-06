package com.jujin.agent.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 真集成测试: 验证 DbCompactHook 对"已产生 MVStore 空洞"的 H2 库执行
 * SHUTDOWN COMPACT 后文件明显收缩, 且数据完好。
 *
 * <p>场景: 写入 ~4MB 数据 → 删除 80% 行(MVStore 文件不收缩) →
 * hook 以 2MB 阈值触发 compact → 文件显著变小, 剩余行数不变。
 */
class DbCompactHookTest {

    @TempDir
    Path tempDir;

    private static final String PAYLOAD = "x".repeat(1900);

    @Test
    void compactsOversizedDbFileAndKeepsData() throws Exception {
        String url = "jdbc:h2:file:" + tempDir.resolve("testdb") + ";TRACE_LEVEL_FILE=0";
        Path dbFile = tempDir.resolve("testdb.mv.db");

        // 1. 建库, 写入 3000 行(~4MB)
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY, payload VARCHAR(2000))");
            c.setAutoCommit(false);
            for (int i = 0; i < 3000; i++) {
                st.execute("INSERT INTO t VALUES (" + i + ", '" + PAYLOAD + "')");
            }
            c.commit();
        }
        long before = Files.size(dbFile);
        assertTrue(before > 2L * 1024 * 1024, "库文件应大于 2MB, 实际 " + before);

        // 2. 删除 80% 行 — MVStore 覆盖写不收缩文件, 空洞产生
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("DELETE FROM t WHERE id % 5 <> 0");
        }
        long afterDelete = Files.size(dbFile);

        // 3. hook 以 2MB 阈值触发 compact
        new DbCompactHook(2L * 1024 * 1024).compactIfNeeded("test", url, "sa", "");
        long after = Files.size(dbFile);

        // 4. 断言: 文件显著收缩(至少减半), 剩余 600 行数据完好
        assertTrue(after < before / 2,
            "compact 后应显著收缩: before=" + before + " afterDelete=" + afterDelete + " after=" + after);
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            rs.next();
            assertEquals(600, rs.getInt(1));
        }
    }

    @Test
    void skipsSmallDbFile() throws Exception {
        String url = "jdbc:h2:file:" + tempDir.resolve("tiny") + ";TRACE_LEVEL_FILE=0";
        Path dbFile = tempDir.resolve("tiny.mv.db");
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            st.execute("INSERT INTO t VALUES (1)");
        }
        long before = Files.size(dbFile);
        // 阈值 8G(高于默认4G) — 不触发
        new DbCompactHook(8L * 1024 * 1024 * 1024).compactIfNeeded("test", url, "sa", "");
        assertEquals(before, Files.size(dbFile), "未超阈值时文件不应变化");
    }
}
