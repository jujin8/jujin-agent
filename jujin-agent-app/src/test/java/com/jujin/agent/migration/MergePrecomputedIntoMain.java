package com.jujin.agent.migration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

/**
 * 一次性迁移：把 precomputed 库（precomputed_factors / tech_indicators /
 * stock_daily_meta / market_context）合并入主库 fundamentals（方案 A：
 * 三库 → 两库，market 快照库保持独立）。
 *
 * <p>幂等：目标表已有数据（COUNT&gt;0）则跳过；表 DDL 与
 * {@code PrecomputedFactorStore.ensureTables()} 保持一致（写死复制，工具为一次性，
 * 跑完即归档）。索引在主库由应用启动时 ensureTables 自动补建。
 *
 * <p>运行（应用停止后）：先备份 store/*.mv.db，再执行
 * {@code java -cp <test-classes:runtime-cp> com.jujin.agent.migration.MergePrecomputedIntoMain [baseDir]}
 * 默认 baseDir = ~/.jujin-agent。
 */
public final class MergePrecomputedIntoMain {

    /** 与 PrecomputedFactorStore.ensureTables 的 DDL 常量一致。 */
    private static final List<String> DDL = List.of(
        """
        CREATE TABLE IF NOT EXISTS precomputed_factors (
            code              VARCHAR(6)  NOT NULL,
            as_of             DATE        NOT NULL,
            factors_json      CLOB        NOT NULL,
            available_count   INT         DEFAULT 0,
            computed_at       TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (code, as_of)
        )""",
        """
        CREATE TABLE IF NOT EXISTS market_context (
            as_of               DATE    NOT NULL PRIMARY KEY,
            timing_score        DOUBLE DEFAULT 50,
            drawdown_60d        DOUBLE DEFAULT 0,
            trend_regime        INT    DEFAULT 1,
            benchmark_change    DOUBLE DEFAULT 0,
            sector_heat_json    CLOB,
            computed_at         TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )""",
        """
        CREATE TABLE IF NOT EXISTS stock_daily_meta (
            code         VARCHAR(6) NOT NULL,
            as_of        DATE       NOT NULL,
            is_st        BOOLEAN    DEFAULT FALSE,
            tradeable    BOOLEAN    DEFAULT FALSE,
            liquid       BOOLEAN    DEFAULT FALSE,
            close_price  DOUBLE     DEFAULT 0,
            open_price   DOUBLE     DEFAULT 0,
            PRIMARY KEY (code, as_of)
        )""",
        """
        CREATE TABLE IF NOT EXISTS tech_indicators (
            code              VARCHAR(6)  NOT NULL,
            as_of             DATE        NOT NULL,
            indicators_json   CLOB        NOT NULL,
            computed_at       TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (code, as_of)
        )""");

    private static final List<String> INDEXES = List.of(
        "CREATE INDEX IF NOT EXISTS idx_pcf_asof ON precomputed_factors(as_of)",
        "CREATE INDEX IF NOT EXISTS idx_pcf_code ON precomputed_factors(code)",
        "CREATE INDEX IF NOT EXISTS idx_ti_asof  ON tech_indicators(as_of)",
        "CREATE INDEX IF NOT EXISTS idx_ti_code  ON tech_indicators(code)");

    private static final List<String> TABLES = List.of(
        "PRECOMPUTED_FACTORS", "TECH_INDICATORS", "STOCK_DAILY_META", "MARKET_CONTEXT");

    private MergePrecomputedIntoMain() {}

    /** 一次性迁移脚本 — 仅三库→两库合并前使用（源为已废弃的 store/precomputed 库）。 */
    public static void main(String[] args) throws Exception {
        Path base = args.length > 0 ? Path.of(args[0]) : Path.of(System.getProperty("user.home"), ".jujin-agent");
        Path srcFile = base.resolve("store/precomputed");
        Path dstFile = base.resolve("store/fundamentals");
        if (!Files.exists(Path.of(dstFile + ".mv.db"))) {
            System.err.println("目标主库不存在: " + dstFile + ".mv.db — 先启动过一次应用再迁移");
            System.exit(2);
        }
        System.out.println("源: " + srcFile + ".mv.db");
        System.out.println("目标: " + dstFile + ".mv.db");

        String srcUrl = "jdbc:h2:file:" + srcFile;
        String dstUrl = "jdbc:h2:file:" + dstFile;
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection dst = DriverManager.getConnection(dstUrl, "sa", "")) {
            for (String ddl : DDL) {
                try (Statement st = dst.createStatement()) { st.execute(ddl); }
            }
            for (String idx : INDEXES) {
                try (Statement st = dst.createStatement()) { st.execute(idx); }
            }
            for (String table : TABLES) {
                migrateTable(src, dst, table);
            }
        }
        System.out.println("迁移完成。旧文件保留: " + srcFile + ".mv.db（确认后手动删除）");
    }

    private static void migrateTable(Connection src, Connection dst, String table) throws Exception {
        long existing = count(dst, table);
        if (existing > 0) {
            System.out.printf("[skip] %s 已有 %d 行（幂等跳过）%n", table, existing);
            return;
        }
        long srcCount = count(src, table);
        System.out.printf("[copy] %s: %d 行 → ", table, srcCount);
        String cols;
        try (ResultSet rs = src.getMetaData().getColumns(null, "PUBLIC", table, null)) {
            var names = new java.util.ArrayList<String>();
            while (rs.next()) names.add(rs.getString("COLUMN_NAME"));
            cols = String.join(", ", names);
        }
        String insertSql = "INSERT INTO " + table + " (" + cols + ") VALUES (" +
            String.join(", ", java.util.Collections.nCopies(cols.split(", ").length, "?")) + ")";
        dst.setAutoCommit(false);
        long copied = 0;
        try (Statement st = src.createStatement()) {
            st.setFetchSize(2000);
            try (ResultSet rs = st.executeQuery("SELECT * FROM " + table);
                 PreparedStatement ps = dst.prepareStatement(insertSql)) {
                int n = rs.getMetaData().getColumnCount();
                int batch = 0;
                while (rs.next()) {
                    for (int i = 1; i <= n; i++) ps.setObject(i, rs.getObject(i));
                    ps.addBatch();
                    if (++batch >= 500) { ps.executeBatch(); dst.commit(); batch = 0; }
                    copied++;
                }
                if (batch > 0) { ps.executeBatch(); dst.commit(); }
            }
        } finally {
            dst.setAutoCommit(true);
        }
        long dstCount = count(dst, table);
        System.out.printf("%d 行 ✓%n", dstCount);
        if (dstCount != srcCount) {
            throw new IllegalStateException(table + " 行数不一致: src=" + srcCount + " dst=" + dstCount);
        }
    }

    private static long count(Connection c, String table) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
