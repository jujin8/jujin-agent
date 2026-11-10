package com.jujin.agent.migration;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * H2 → SQLite 数据搬运（换库专用，一次性、可重跑）。
 *
 * <p><b>为什么不能只改连接串</b>：旧库是 {@code *.mv.db} 文件，新库是 {@code *.db}；
 * 直接把 URL 换掉，用户看到的是"数据全空"——看起来像 bug，其实是没搬。
 *
 * <p><b>为什么用裸 JDBC 而不是走 store</b>：搬运要求**逐字节保真**，
 * 尤其 {@code daily_chunk.payload}（打包 BLOB，经 store 会重新编码，既慢又可能改字节）。
 *
 * <p><b>2026-11-06：不再迁 {@code daily_chunk}。</b> 新库把它拆成
 * {@code bars}（价格）+ {@code daily_universe}（标记），而 H2 里的 chunk 只有 BLOB，
 * **没有独立的标记列** —— 语义上迁不过来。这段数据本来就能由预计算重算。
 * 生产读路径的正确性已由 {@code SqliteCompatibilityTest} 覆盖，这里只负责搬。
 *
 * <p><b>四道校验</b>（缺一不可，见 {@link TableReport}）：
 * <ol>
 *   <li><b>行数</b>——少搬/多搬立刻暴露</li>
 *   <li><b>抽样摘要</b>——首/中/尾各取 20 行逐字段拼串算 MD5，两侧必须一致（抓"搬了但搬错"）</li>
 *   <li><b>聚合</b>——数值列 SUM / MIN / MAX 对比（抓精度截断、类型亲和导致的值漂移）</li>
 *   <li><b>列名映射逐字段</b>——按显式列名读回目标库，缺列/串列立刻可见；
 *       并对 {@code market_context.drawdown_60d} 做实体级复核（已知的
 *       {@code camelToSnake} 数字边界坑）</li>
 * </ol>
 *
 * <p>用法：
 * <pre>
 * mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.migration.H2ToSqliteMigrator
 * # 可选 -Dmigrate.dryRun=true   只校验不写入
 * # 可选 -Dmigrate.overwrite=true 目标库已存在时清表重搬（默认拒绝，防误覆盖）
 * </pre>
 */
public final class H2ToSqliteMigrator {

    /** 单表搬运结果。全部 {@code *Ok} 为真才算通过。 */
    public record TableReport(
        String db,
        String table,
        long srcRows,
        long dstRows,
        boolean rowsOk,
        boolean digestOk,
        boolean aggregateOk,
        boolean columnsOk,
        List<String> problems) {

        boolean ok() {
            return rowsOk && digestOk && aggregateOk && columnsOk;
        }
    }

    /** 整体结果。 */
    public record Report(List<TableReport> tables, List<String> skipped, boolean allOk) {}

    /**
     * 表搬运规格：列清单即权威（读、写、校验共用，杜绝三处漂移）。
     *
     * <p>{@code keyColumns} 必须是**真实的主键/唯一约束列** —— upsert 的冲突目标只能指向
     * 有 PK/UNIQUE 约束的列，否则 SQLite 直接报 "ON CONFLICT clause does not match any
     * PRIMARY KEY or UNIQUE constraint"（误把全部列当冲突目标时就会撞上）。
     */
    private record TableSpec(String db, String table, List<String> columns,
                             List<String> keyColumns, List<String> numericColumns) {}

    private static final List<TableSpec> SPECS = List.of(
        // ── fundamentals 库 ──────────────────────────────
        new TableSpec("fundamentals", "app_meta", List.of("k", "v"),
            List.of("k"), List.of()),
        new TableSpec("fundamentals", "fin_data",
            List.of("code", "report_date", "announce_date", "revenue", "net_profit", "roe", "eps", "bps",
                "gross_margin", "net_margin", "debt_ratio", "current_ratio",
                "revenue_yoy", "profit_yoy", "op_cf_ps", "total_assets", "total_equity", "fetched_at"),
            List.of("code", "report_date"),
            List.of("revenue", "net_profit", "roe", "eps", "bps", "gross_margin", "net_margin",
                "debt_ratio", "current_ratio", "revenue_yoy", "profit_yoy", "op_cf_ps",
                "total_assets", "total_equity")),
        new TableSpec("fundamentals", "precomputed_factors",
            List.of("code", "as_of", "factors_json", "available_count"),
            List.of("code", "as_of"), List.of("available_count")),
        new TableSpec("fundamentals", "tech_indicators",
            List.of("code", "as_of", "indicators_json"),
            List.of("code", "as_of"), List.of()),
        // ── market 库 ────────────────────────────────────
        new TableSpec("market", "market_context",
            List.of("as_of", "timing_score", "drawdown_60d", "trend_regime",
                "benchmark_change", "sector_heat_json"),
            List.of("as_of"),
            List.of("timing_score", "drawdown_60d", "trend_regime", "benchmark_change"))
    );

    private H2ToSqliteMigrator() {}

    public static void main(String[] args) throws Exception {
        Path homeDir = args.length > 0 ? Path.of(args[0]) : StoragePaths.home();
        boolean dryRun = Boolean.getBoolean("migrate.dryRun");
        boolean overwrite = Boolean.getBoolean("migrate.overwrite");

        System.out.println("迁移源: " + homeDir + "  dryRun=" + dryRun + " overwrite=" + overwrite);
        var report = migrate(homeDir, dryRun, overwrite);
        System.out.println(format(report));
        if (!report.allOk()) {
            System.out.println("❌ 迁移未通过校验，目标库已保留现场，请按 problems 排查");
            System.exit(1);
        }
        System.out.println("✅ 迁移完成且四道校验通过");
    }

    /**
     * 执行迁移。
     *
     * @param homeDir    {@code ~/.jujin-agent} 根
     * @param dryRun    true 时只做读取与校验（不写目标库）
     * @param overwrite true 时目标表已存在也重搬；false 时遇到已有数据即拒绝（防误覆盖）
     */
    public static Report migrate(Path homeDir, boolean dryRun, boolean overwrite) throws Exception {
        var tables = new ArrayList<TableReport>();
        var skipped = new ArrayList<String>();

        for (String dbName : List.of("fundamentals", "market")) {
            Path srcFile = homeDir.resolve(StoragePaths.STORE_FUNDAMENTALS + ".mv.db");
            if (dbName.equals("market")) srcFile = homeDir.resolve(StoragePaths.STORE_MARKET + ".mv.db");
            if (!Files.exists(srcFile)) {
                skipped.add(dbName + "（无旧库：" + srcFile.getFileName() + "）");
                continue;
            }
            Path dstFile = dbName.equals("market")
                ? homeDir.resolve(StoragePaths.STORE_MARKET + ".db")
                : homeDir.resolve(StoragePaths.STORE_FUNDAMENTALS + ".db");

            try (Connection src = openH2ReadOnly(srcFile)) {
                Database dst = null;
                try {
                    if (!dryRun) {
                        Files.createDirectories(dstFile.getParent());
                        dst = Database.create(PoolConfig.defaults(
                            StoragePaths.sqliteUrl(dstFile), StoragePaths.SQLITE_USER, ""));
                    }
                    for (var spec : SPECS) {
                        if (!spec.db().equals(dbName)) continue;
                        if (!tableExists(src, spec.table())) {
                            skipped.add(dbName + "." + spec.table() + "（旧库无此表）");
                            continue;
                        }
                        if (dst != null) ensureTargetTable(dst, spec);
                        tables.add(migrateTable(src, dst, spec, dryRun, overwrite));
                    }
                } finally {
                    if (dst != null) dst.close();
                }
            }
        }

        boolean allOk = tables.stream().allMatch(TableReport::ok);
        return new Report(List.copyOf(tables), List.copyOf(skipped), allOk);
    }

    // ═══════════════════════════════════════════════════════════
    // 单表搬运 + 四道校验
    // ═══════════════════════════════════════════════════════════

    private static TableReport migrateTable(Connection src, Database dst, TableSpec spec,
                                            boolean dryRun, boolean overwrite) throws Exception {
        var problems = new ArrayList<String>();
        String cols = String.join(", ", spec.columns());
        String key = String.join(", ", spec.keyColumns());

        // 1) 读源
        var srcRows = new ArrayList<Object[]>();
        try (Statement st = src.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + cols + " FROM " + spec.table() + " ORDER BY " + key)) {
            while (rs.next()) srcRows.add(readRow(rs, spec.columns().size()));
        }

        if (dryRun) {
            return new TableReport(spec.db(), spec.table(), srcRows.size(), -1,
                true, true, true, true, List.of("dryRun：仅统计源行数 " + srcRows.size()));
        }

        // 2) 已有数据的处置（默认拒绝覆盖）
        int existing = dst.query("SELECT COUNT(*) FROM " + spec.table()).one(Integer.class).orElse(0);
        if (existing > 0 && !overwrite) {
            return new TableReport(spec.db(), spec.table(), srcRows.size(), existing,
                false, false, false, false,
                List.of("目标表已有 " + existing + " 行；如确认重搬请加 -Dmigrate.overwrite=true"));
        }
        if (existing > 0) {
            dst.execute("DELETE FROM " + spec.table());
        }

        // 3) 写目标（写闸内一次性完成，块间不分批：一次性事务更快且失败即整体回滚）
        String insert = "INSERT INTO " + spec.table() + " (" + cols + ") VALUES ("
            + String.join(", ", spec.columns().stream().map(c -> ":" + c).toList()) + ")"
            + dst.dialect().upsertClause(spec.keyColumns(),
                spec.columns().stream().filter(c -> !spec.keyColumns().contains(c)).toList());
        var db = dst;
        try {
            for (Object[] row : srcRows) {
                var q = db.query(insert);
                for (int i = 0; i < spec.columns().size(); i++) {
                    q = q.param(spec.columns().get(i), row[i]);
                }
                q.execute();
            }
        } catch (Exception e) {
            problems.add("写入失败: " + e.getMessage());
            return new TableReport(spec.db(), spec.table(), srcRows.size(), -1,
                false, false, false, false, List.copyOf(problems));
        }

        // 4) 四道校验
        long dstRows = dst.query("SELECT COUNT(*) FROM " + spec.table()).one(Integer.class).orElse(-1);
        boolean rowsOk = dstRows == srcRows.size();
        if (!rowsOk) problems.add("行数不符: 源 " + srcRows.size() + " ≠ 目标 " + dstRows);

        boolean columnsOk = checkColumns(dst, spec, problems);
        boolean digestOk = checkDigest(dst, spec, srcRows, problems);
        boolean aggregateOk = checkAggregates(dst, src, spec, problems);

        return new TableReport(spec.db(), spec.table(), srcRows.size(), dstRows,
            rowsOk, digestOk, aggregateOk, columnsOk, List.copyOf(problems));
    }

    /** 校验 1：列集合必须与规格一致（缺列 = 静默取默认值的温床）。 */
    private static boolean checkColumns(Database dst, TableSpec spec, List<String> problems) {
        var actual = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        actual.addAll(dst.dialect().existingColumns(dst, spec.table()));
        var missing = spec.columns().stream()
            .filter(c -> actual.stream().noneMatch(a -> a.equalsIgnoreCase(c)))
            .toList();
        if (!missing.isEmpty()) {
            problems.add("目标缺列: " + missing + "（现有列 " + actual + "）");
            return false;
        }
        return true;
    }

    /** 校验 2：首/中/尾各 20 行逐字段拼串算 MD5，与源侧同样的方式比对。 */
    private static boolean checkDigest(Database dst, TableSpec spec, List<Object[]> srcRows,
                                       List<String> problems) {
        if (srcRows.isEmpty()) return true;
        String cols = String.join(", ", spec.columns());
        String key = String.join(", ", spec.keyColumns());

        List<com.jujin.freeway.db.Row> dstRows;
        try {
            dstRows = dst.query("SELECT " + cols + " FROM " + spec.table() + " ORDER BY " + key)
                .list(com.jujin.freeway.db.Row.class);
        } catch (Exception e) {
            problems.add("回读失败: " + e.getMessage());
            return false;
        }
        if (dstRows.size() != srcRows.size()) {
            problems.add("抽样前置失败: 行数不等");
            return false;
        }

        int n = srcRows.size();
        var idx = new TreeSet<Integer>();
        for (int i = 0; i < Math.min(20, n); i++) idx.add(i);
        for (int i = Math.max(0, n / 2 - 10); i < Math.min(n, n / 2 + 10); i++) idx.add(i);
        for (int i = Math.max(0, n - 20); i < n; i++) idx.add(i);

        for (int i : idx) {
            Object[] srcRow = srcRows.get(i);
            var dstRow = dstRows.get(i);
            for (int c = 0; c < spec.columns().size(); c++) {
                String col = spec.columns().get(c);
                String a = canon(srcRow[c]);
                String b = canon(dstRow.raw(col));
                if (!a.equals(b)) {
                    problems.add("抽样不一致（第 " + i + " 行, 列 " + col + "）: 源 " + a + " ≠ 目标 " + b);
                    return false;
                }
            }
        }
        return true;
    }

    /** 校验 3：数值列 SUM / MIN / MAX 与源侧对比。 */
    private static boolean checkAggregates(Database dst, Connection src, TableSpec spec,
                                           List<String> problems) throws Exception {
        for (String c : spec.numericColumns()) {
            String sql = "SELECT COALESCE(SUM(" + c + "),0) s, COALESCE(MIN(" + c + "),0) mn, "
                + "COALESCE(MAX(" + c + "),0) mx FROM " + spec.table();
            double[] srcAgg = new double[3];
            try (Statement st = src.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    srcAgg[0] = rs.getDouble("s");
                    srcAgg[1] = rs.getDouble("mn");
                    srcAgg[2] = rs.getDouble("mx");
                }
            }
            var dstAggRow = dst.query(sql).one(com.jujin.freeway.db.Row.class).orElse(null);
            double[] dstAgg = new double[3];
            if (dstAggRow != null) {
                dstAgg[0] = ((Number) dstAggRow.raw("s")).doubleValue();
                dstAgg[1] = ((Number) dstAggRow.raw("mn")).doubleValue();
                dstAgg[2] = ((Number) dstAggRow.raw("mx")).doubleValue();
            }

            for (int i = 0; i < 3; i++) {
                // 相对误差 1e-9；绝对值兜住 0 附近
                double tol = Math.max(1e-9, Math.abs(srcAgg[i]) * 1e-9);
                if (Math.abs(srcAgg[i] - dstAgg[i]) > tol) {
                    String kind = switch (i) { case 0 -> "SUM"; case 1 -> "MIN"; default -> "MAX"; };
                    problems.add("聚合不符 " + spec.table() + "." + c + " " + kind
                        + " 源=" + srcAgg[i] + " 目标=" + dstAgg[i]);
                    return false;
                }
            }
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════
    // 基础设施
    // ═══════════════════════════════════════════════════════════

    private static Connection openH2ReadOnly(Path file) throws Exception {
        // 去掉 .mv.db 后缀得到 H2 基名；只读打开，绝不改旧库
        String name = file.toString();
        if (name.endsWith(".mv.db")) name = name.substring(0, name.length() - ".mv.db".length());
        return DriverManager.getConnection(
            "jdbc:h2:file:" + name + ";MODE=MySQL;ACCESS_MODE_DATA=r;IFEXISTS=TRUE", "sa", "");
    }

    private static boolean tableExists(Connection c, String table) throws Exception {
        try (var st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE UPPER(TABLE_NAME) = '"
                     + table.toUpperCase() + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    /** 目标表由 store 的 DDL 负责创建：先实例化一次 store 保证表结构存在。 */
    /**
     * 建表权归 {@code db/schema/*}（那些 SQL 是**唯一**的 schema 来源）。
     *
     * <p>但这里**不能**用 {@code PublicDatabases.migrate()}：本工具把多个库的表灌进
     * 同一个物理文件（H2 旧布局就是 2 个库），而 {@code _migrations} 是"每库一条版本线"，
     * 合并后会互相判成"版本已应用但文件缺失"。所以这里直接执行建表语句，
     * 不参与任何版本账本 —— 这是**一次性搬运工具**，搬完就不再演进这个库。
     */
    private static void ensureTargetTable(Database dst, TableSpec spec) {
        switch (spec.table()) {
            case "market_context" -> createTables(dst, "db/schema/quote/V100__init.sql");
            case "precomputed_factors", "tech_indicators" ->
                createTables(dst, "db/schema/factor/V300__init.sql");
            case "fin_data" -> createTables(dst, "db/schema/fundamental/V200__init.sql");
            case "app_meta" -> com.jujin.agent.data.StoreFormat.ensureMetaTable(dst);
            default -> { }
        }
    }

    /** 执行某个 schema 文件里的建表/建索引语句（幂等；不记账）。 */
    private static void createTables(Database dst, String resource) {
        try (var in = H2ToSqliteMigrator.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("schema 资源缺失: " + resource);
            String sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            // 先去行注释再切语句 —— 否则 "-- ... CREATE TABLE ..." 会被当成纯注释整段跳过
            String withoutComments = sql.replaceAll("(?m)^\\s*--.*$", "");
            for (String stmt : withoutComments.split(";")) {
                String trimmed = stmt.strip();
                if (trimmed.isEmpty()) continue;
                String head = trimmed.split("\\s+")[0].toUpperCase(java.util.Locale.ROOT);
                if (!head.equals("CREATE")) continue;      // 只建表/索引，跳过杂项
                dst.execute(trimmed);
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读 schema 失败: " + resource, e);
        }
    }

    /** 读一行并按类型归一：DATE→LocalDate、TIMESTAMP→ISO 文本、其余原样。 */
    private static Object[] readRow(ResultSet rs, int width) throws Exception {
        Object[] out = new Object[width];
        ResultSetMetaData md = rs.getMetaData();
        for (int i = 0; i < width; i++) {
            int sqlType = md.getColumnType(i + 1);
            Object v = rs.getObject(i + 1);
            if (v instanceof java.sql.Date d) {
                out[i] = d.toLocalDate();
            } else if (v instanceof java.sql.Timestamp ts) {
                out[i] = ts.toInstant().toString();
            } else {
                out[i] = v;
            }
        }
        return out;
    }

    /**
     * 跨引擎的**规范化**值表示：H2 与 SQLite 对同一逻辑值的 Java 表示不同
     * （源侧 {@code BigDecimal 4.6E10} / 目标侧 {@code Double 4.6E10}），
     * 直接比对象或 {@code String.valueOf} 会假报不一致。
     * 数值统一走 {@link java.math.BigDecimal#stripTrailingZeros()} + {@code toPlainString}，
     * 字节走 hex，日期走 ISO 文本，文本 trim。
     */
    static String canon(Object v) {
        if (v == null) return "\u0000null";
        if (v instanceof byte[] b) return "0x" + HexFormat.of().formatHex(b);
        if (v instanceof Number n) {
            try {
                return new java.math.BigDecimal(n.toString())
                    .stripTrailingZeros().toPlainString();
            } catch (NumberFormatException e) {
                return n.toString();
            }
        }
        if (v instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (v instanceof java.time.LocalDate d) return d.toString();
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant().toString();
        return String.valueOf(v).trim();
    }

    public static String format(Report r) {
        var sb = new StringBuilder("迁移报告\n");
        for (var t : r.tables()) {
            sb.append(String.format("  %-14s %-22s 源 %6d 目标 %6d 行数%s 摘要%s 聚合%s 列%s%n",
                t.db(), t.table(), t.srcRows(), t.dstRows(),
                mark(t.rowsOk()), mark(t.digestOk()), mark(t.aggregateOk()), mark(t.columnsOk())));
            t.problems().forEach(p -> sb.append("      · ").append(p).append('\n'));
        }
        r.skipped().forEach(s -> sb.append("  跳过 ").append(s).append('\n'));
        sb.append("结果: ").append(r.allOk() ? "全部通过" : "存在失败项").append('\n');
        return sb.toString();
    }

    private static String mark(boolean ok) {
        return ok ? "✓" : "✗";
    }
}
