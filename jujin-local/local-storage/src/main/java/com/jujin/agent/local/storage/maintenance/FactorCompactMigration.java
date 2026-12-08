package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.local.storage.db.FactorKeyCatalog;
import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把 {@code factor.db} 的旧 JSON 表（precomputed_factors / tech_indicators）
 * 重编码为紧凑 v2 表（precomputed_factors_v2 / tech_indicators_v2）。
 *
 * <p><b>只操作 --db 指定的那个文件</b>（通常是真实库的副本）。工具本身不复制、
 * 不删除、不 vacuum；复制由 {@code scripts/compact-factor-db.sh} 负责，源库保持只读。
 *
 * <p>用法：
 * <pre>
 *   java -cp jujin-agent.jar com.jujin.agent.app.tools.FactorCompactTool \
 *        --db /tmp/factor-copy.db [--verify] [--batch=5000]
 * </pre>
 * {@code --verify} 会逐行比对旧 JSON 与 v2 解码结果（值按 6 位小数比较）。
 */
public final class FactorCompactMigration {

    private FactorCompactMigration() {}

    public static void run(Path dbPath, boolean verify, int batchSize,
                           java.util.List<String> seedFactorNames) throws Exception {
        run(dbPath, verify, batchSize, seedFactorNames, false);
    }

    /**
     * @param purgeJson 校验通过后删除"已有 v2 对应行"的旧 JSON 行（默认 false）。
     *                  归档路径由 FactorArchiver 按年清理，这里只作为可选的手工瘦身。
     */
    public static void run(Path dbPath, boolean verify, int batchSize,
                           java.util.List<String> seedFactorNames, boolean purgeJson) throws Exception {
        run(dbPath, verify, batchSize, seedFactorNames, purgeJson, false);
    }

    /**
     * @param skipCompact true = 只校验/清理，不重新编码（已 compact 的副本复验用）。
     */
    public static void run(Path dbPath, boolean verify, int batchSize,
                           java.util.List<String> seedFactorNames, boolean purgeJson,
                           boolean skipCompact) throws Exception {
        run(dbPath, verify, batchSize, seedFactorNames, purgeJson, skipCompact, false);
    }

    /**
     * @param vacuum 清理 JSON 后是否 VACUUM（真正回收文件空间；只删行文件不会变小）。
     */
    public static void run(Path dbPath, boolean verify, int batchSize,
                           java.util.List<String> seedFactorNames, boolean purgeJson,
                           boolean skipCompact, boolean vacuum) throws Exception {
        long sizeBefore = Files.size(dbPath);
        System.out.println("== FactorCompactMigration: " + dbPath + "（" + sizeBefore + " 字节）");

        try (Database db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(dbPath), StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            seedFactorNames(db, seedFactorNames);

            long factors;
            long tech;
            if (skipCompact) {
                System.out.println("-- skip-compact：跳过编码，只做校验/清理");
                factors = 0;
                tech = 0;
            } else {
                factors = compactFactors(db, batchSize);
                tech = compactTech(db, batchSize);
            }

            long jsonFactors = count(db, "precomputed_factors");
            long v2Factors = count(db, "precomputed_factors_v2");
            long jsonTech = count(db, "tech_indicators");
            long v2Tech = count(db, "tech_indicators_v2");
            long catalog = count(db, "factor_key_catalog");
            System.out.printf("因子: JSON %d 行 → v2 %d 行（本次写入 %d）%n",
                jsonFactors, v2Factors, factors);
            System.out.printf("技术指标: JSON %d 行 → v2 %d 行（本次写入 %d）%n",
                jsonTech, v2Tech, tech);
            System.out.println("catalog: " + catalog + " 条");

            if (verify) {
                verify(db, batchSize);
            }
            if (purgeJson) {
                if (!verify) {
                    throw new IllegalArgumentException("--purge-json 必须先通过校验（--verify）");
                }
                long purged = purgeVerifiedJson(db);
                System.out.println("已清理旧 JSON 行（仅删除已有 v2 对应的行）: " + purged);
                if (vacuum) {
                    long vacuumBefore = Files.size(dbPath);
                    long t0 = System.currentTimeMillis();
                    db.execute("VACUUM");
                    System.out.println("VACUUM 完成：" + vacuumBefore + " → " + Files.size(dbPath)
                        + " 字节（" + (System.currentTimeMillis() - t0) + "ms）");
                }
            }
        }

        long sizeAfter = Files.size(dbPath);
        System.out.println("文件大小: " + sizeBefore + " → " + sizeAfter + " 字节"
            + (sizeAfter < sizeBefore ? "（缩小 " + (sizeBefore - sizeAfter) + "）" : ""));
        System.out.println("== 完成");
    }

    /** 预置 catalog 名称（app 侧传 Factor enum 名称）：先枚举声明顺序 → 副本之间 id 可比。 */
    private static void seedFactorNames(Database db, java.util.List<String> names) {
        var catalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_FACTOR);
        for (String name : names) catalog.idOf(name);
        System.out.println("catalog 预置 factor 名称: " + names.size());
    }

    /** 删除"已有 v2 对应行"的旧 JSON 行（保守：没有 v2 对应的行一律保留）。 */
    private static long purgeVerifiedJson(Database db) {
        final long[] removed = {0};
        db.transaction(() -> {
            removed[0] += db.query("DELETE FROM precomputed_factors WHERE EXISTS ("
                    + "SELECT 1 FROM precomputed_factors_v2 v WHERE v.code = precomputed_factors.code "
                    + "AND v.as_of = precomputed_factors.as_of)").execute().rows();
            removed[0] += db.query("DELETE FROM tech_indicators WHERE EXISTS ("
                    + "SELECT 1 FROM tech_indicators_v2 v WHERE v.code = tech_indicators.code "
                    + "AND v.as_of = tech_indicators.as_of)").execute().rows();
        });
        return removed[0];
    }

    private static long compactFactors(Database db, int batchSize) {
        var store = new PrecomputedFactorStore(db,
            PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
        long written = 0;
        String lastCode = null;
        LocalDate lastAsOf = null;
        while (true) {
            var rows = readFactorPage(db, lastCode, lastAsOf, batchSize);
            if (rows.isEmpty()) break;
            var batch = new ArrayList<FactorRow>(rows.size());
            for (var r : rows) {
                String code = r.asString("code");
                LocalDate asOf = parseDate(r.asString("as_of"));
                var factors = PrecomputedFactorStore.deserializeFactorMap(r.asString("factors_json"));
                batch.add(new FactorRow(code, asOf, factors,
                    r.asInt("available_count") == null ? factors.size() : r.asInt("available_count")));
                lastCode = code;
                lastAsOf = asOf;
            }
            store.upsertFactorsBatch(batch);
            written += batch.size();
            if (written % 100_000 < batchSize) {
                System.out.println("  因子已迁移 " + written + " 行…");
            }
        }
        return written;
    }

    private static long compactTech(Database db, int batchSize) {
        var store = new PrecomputedFactorStore(db,
            PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
        long written = 0;
        String lastCode = null;
        LocalDate lastAsOf = null;
        while (true) {
            var rows = readTechPage(db, lastCode, lastAsOf, batchSize);
            if (rows.isEmpty()) break;
            var batch = new ArrayList<TechRow>(rows.size());
            for (var r : rows) {
                String code = r.asString("code");
                LocalDate asOf = parseDate(r.asString("as_of"));
                batch.add(new TechRow(code, asOf, r.asString("indicators_json")));
                lastCode = code;
                lastAsOf = asOf;
            }
            store.upsertTechBatch(batch);
            written += batch.size();
            if (written % 100_000 < batchSize) {
                System.out.println("  技术指标已迁移 " + written + " 行…");
            }
        }
        return written;
    }

    private static List<Row> readFactorPage(Database db, String lastCode, LocalDate lastAsOf,
                                            int limit) {
        String sql = "SELECT code, as_of, factors_json, available_count FROM precomputed_factors";
        if (lastCode == null) {
            return db.query(sql + " ORDER BY code, as_of LIMIT " + limit).list(Row.class);
        }
        return db.query(sql + " WHERE (code > :code OR (code = :code AND as_of > :as_of)) "
                + "ORDER BY code, as_of LIMIT " + limit)
            .bind("code", lastCode)
            .bind("as_of", lastAsOf.toString())
            .list(Row.class);
    }

    private static List<Row> readTechPage(Database db, String lastCode, LocalDate lastAsOf,
                                          int limit) {
        String sql = "SELECT code, as_of, indicators_json FROM tech_indicators";
        if (lastCode == null) {
            return db.query(sql + " ORDER BY code, as_of LIMIT " + limit).list(Row.class);
        }
        return db.query(sql + " WHERE (code > :code OR (code = :code AND as_of > :as_of)) "
                + "ORDER BY code, as_of LIMIT " + limit)
            .bind("code", lastCode)
            .bind("as_of", lastAsOf.toString())
            .list(Row.class);
    }

    /** 全量比对：JSON 解析结果 vs v2 解码结果（含"只在一侧存在"的行）。 */
    private static void verify(Database db, int batchSize) {
        System.out.println("== 校验（JSON ↔ v2 全量比对）");
        assertSetsMatch(db, "precomputed_factors", "precomputed_factors_v2");
        assertSetsMatch(db, "tech_indicators", "tech_indicators_v2");
        var factorCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_FACTOR);
        var techCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_TECH);

        long compared = 0, mismatched = 0;
        String lastCode = null;
        LocalDate lastAsOf = null;
        while (true) {
            var rows = readVerifyFactorPage(db, lastCode, lastAsOf, batchSize);
            if (rows.isEmpty()) break;
            for (var r : rows) {
                String code = r.asString("code");
                LocalDate asOf = parseDate(r.asString("as_of"));
                lastCode = code;
                lastAsOf = asOf;
                compared++;
                var json = PrecomputedFactorStore.deserializeFactorMap(r.asString("factors_json"));
                try {
                    var decoded = decode(r.asBytes("payload"), r.asInt("format_version"), factorCatalog);
                    if (!FactorCompactCodec.sameAtStoragePrecision(json, decoded)) {
                        mismatched++;
                        if (mismatched <= 5) {
                            System.out.println("  ✗ 因子不一致 " + code + "@" + asOf
                                + " json=" + json.size() + " v2=" + decoded.size());
                        }
                    }
                } catch (RuntimeException e) {
                    mismatched++;
                    if (mismatched <= 5) {
                        System.out.println("  ✗ 因子解码失败 " + code + "@" + asOf + ": " + e.getMessage());
                    }
                }
            }
        }
        System.out.println("因子比对: " + compared + " 行，不一致 " + mismatched);

        long techCompared = 0, techMismatched = 0;
        lastCode = null;
        lastAsOf = null;
        while (true) {
            var rows = readVerifyTechPage(db, lastCode, lastAsOf, batchSize);
            if (rows.isEmpty()) break;
            for (var r : rows) {
                String code = r.asString("code");
                LocalDate asOf = parseDate(r.asString("as_of"));
                lastCode = code;
                lastAsOf = asOf;
                techCompared++;
                var json = PrecomputedFactorStore.deserializeFactorMap(r.asString("indicators_json"));
                try {
                    var decoded = decode(r.asBytes("payload"), r.asInt("format_version"), techCatalog);
                    if (!FactorCompactCodec.sameAtStoragePrecision(json, decoded)) {
                        techMismatched++;
                        if (techMismatched <= 5) {
                            System.out.println("  ✗ 技术指标不一致 " + code + "@" + asOf);
                        }
                    }
                } catch (RuntimeException e) {
                    techMismatched++;
                    if (techMismatched <= 5) {
                        System.out.println("  ✗ 技术指标解码失败 " + code + "@" + asOf + ": " + e.getMessage());
                    }
                }
            }
        }
        System.out.println("技术指标比对: " + techCompared + " 行，不一致 " + techMismatched);
        if (mismatched > 0 || techMismatched > 0) {
            throw new IllegalStateException("校验失败：JSON 与 v2 不一致");
        }
    }

    /**
     * 集合一致性：JSON 行数 == v2 行数 == JOIN 行数，且两侧都没有孤立行。
     * 只看 JOIN 的话，"JSON 有而 v2 没有"或"v2 有而 JSON 没有"都不会被发现。
     * JSON 已清理（0 行）视为"迁移完成后的清理态"，跳过比对。
     */
    private static void assertSetsMatch(Database db, String jsonTable, String v2Table) {
        long json = count(db, jsonTable);
        long v2 = count(db, v2Table);
        if (json == 0) {
            if (v2 > 0) {
                System.out.println("  " + jsonTable + ": JSON 已清理，跳过比对（v2 " + v2 + " 行）");
            }
            return;
        }
        long join = db.query("SELECT COUNT(*) FROM " + jsonTable + " j JOIN " + v2Table
                + " v ON v.code = j.code AND v.as_of = j.as_of")
            .one(Long.class).orElse(0L);
        long jsonOnly = db.query("SELECT COUNT(*) FROM " + jsonTable + " j WHERE NOT EXISTS ("
                + "SELECT 1 FROM " + v2Table + " v WHERE v.code = j.code AND v.as_of = j.as_of)")
            .one(Long.class).orElse(0L);
        long v2Only = db.query("SELECT COUNT(*) FROM " + v2Table + " v WHERE NOT EXISTS ("
                + "SELECT 1 FROM " + jsonTable + " j WHERE v.code = j.code AND v.as_of = j.as_of)")
            .one(Long.class).orElse(0L);
        if (json != v2 || join != json || jsonOnly > 0 || v2Only > 0) {
            throw new IllegalStateException("JSON 与 v2 集合不一致（" + jsonTable + "）：JSON=" + json
                + " v2=" + v2 + " JOIN=" + join + " JSON-only=" + jsonOnly + " v2-only=" + v2Only
                + "。请重新执行 compact。");
        }
        System.out.printf("  集合一致 %s：%d 行（v2 %d）%n", jsonTable, json, v2);
    }

    private static Map<String, Double> decode(byte[] payload, Integer formatVersion,
                                              FactorKeyCatalog catalog) {
        int version = formatVersion == null ? -1 : formatVersion;
        if (version != FactorCompactCodec.FORMAT_VERSION) {
            throw new IllegalArgumentException("不支持的 payload 版本 " + version);
        }
        var byId = FactorCompactCodec.decode(payload);
        var out = new java.util.HashMap<String, Double>(byId.size() * 2);
        for (var e : byId.entrySet()) {
            String name = catalog.resolveName(e.getKey());
            if (name == null) throw new IllegalArgumentException("catalog 未登记 id=" + e.getKey());
            out.put(name, e.getValue());
        }
        return out;
    }

    private static List<Row> readVerifyFactorPage(Database db, String lastCode, LocalDate lastAsOf,
                                                  int limit) {
        String sql = "SELECT v.code AS code, v.as_of AS as_of, v.payload AS payload, "
            + "v.format_version AS format_version, j.factors_json AS factors_json "
            + "FROM precomputed_factors_v2 v JOIN precomputed_factors j "
            + "ON j.code = v.code AND j.as_of = v.as_of";
        return page(db, sql, lastCode, lastAsOf, limit);
    }

    private static List<Row> readVerifyTechPage(Database db, String lastCode, LocalDate lastAsOf,
                                                int limit) {
        String sql = "SELECT v.code AS code, v.as_of AS as_of, v.payload AS payload, "
            + "v.format_version AS format_version, j.indicators_json AS indicators_json "
            + "FROM tech_indicators_v2 v JOIN tech_indicators j "
            + "ON j.code = v.code AND j.as_of = v.as_of";
        return page(db, sql, lastCode, lastAsOf, limit);
    }

    private static List<Row> page(Database db, String sql, String lastCode, LocalDate lastAsOf,
                                  int limit) {
        if (lastCode == null) {
            return db.query(sql + " ORDER BY v.code, v.as_of LIMIT " + limit).list(Row.class);
        }
        return db.query(sql + " WHERE (v.code > :code OR (v.code = :code AND v.as_of > :as_of)) "
                + "ORDER BY v.code, v.as_of LIMIT " + limit)
            .bind("code", lastCode)
            .bind("as_of", lastAsOf.toString())
            .list(Row.class);
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("空的 as_of");
        return LocalDate.parse(raw.length() > 10 ? raw.substring(0, 10) : raw);
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(0L);
    }
}
