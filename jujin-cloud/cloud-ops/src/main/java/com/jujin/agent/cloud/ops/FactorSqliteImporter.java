package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudFactorCatalog;
import com.jujin.agent.cloud.store.market.PostgresFactorStore;

import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * factor.db → Cloud PG v2 compact 导入器。
 *
 * <p>先校验 {@link FactorCaliber}；过期数据不允许 promote，应先从已导入的
 * quote.bars 重新 precompute。优先直接搬运 v2 二进制 payload，避免展开 JSON。
 */
public final class FactorSqliteImporter {

    public record Result(String dataset, long ingestId, long rowCount, String minKey, String maxKey) {}

    private final Database db;
    private final CloudDataVersionStore versions;
    private final CloudFactorCatalog catalog;

    public FactorSqliteImporter(CloudDatabase database, CloudDataVersionStore versions,
                                CloudFactorCatalog catalog) {
        this.db = database.db();
        this.versions = versions;
        this.catalog = catalog;
    }

    public List<Result> importAndPromote(Path factorDb, String dataVersion) {
        if (factorDb == null || !Files.isRegularFile(factorDb)) {
            throw new IllegalArgumentException("找不到 SQLite factor.db: " + factorDb);
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("dataVersion 不得为空");
        }
        var out = new ArrayList<Result>();
        String checksum = sha256(factorDb);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + factorDb.toAbsolutePath())) {
            String caliber = caliber(conn);
            if (!FactorCaliber.isCurrent(caliber)) {
                throw new IllegalStateException("factor caliber 不是当前口径: " + caliber
                    + "；拒绝导入旧因子，请先从已导入 bars 重新 precompute");
            }
            if (tableExists(conn, "factor_key_catalog")) importCatalog(conn);
            var factor = importFactors(conn, checksum, dataVersion);
            if (factor != null) out.add(factor);
            var tech = importTech(conn, checksum, dataVersion);
            if (tech != null) out.add(tech);
        } catch (Exception e) {
            if (e instanceof IllegalStateException ise) throw ise;
            throw new IllegalStateException("导入 factor.db 失败: " + e.getMessage(), e);
        }
        return List.copyOf(out);
    }

    private void importCatalog(Connection conn) throws Exception {
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT kind, id, name FROM factor_key_catalog")) {
            while (rs.next()) {
                db.execute("INSERT INTO cloud_factor_key(kind, id, name) VALUES (?, ?, ?) "
                        + "ON CONFLICT (kind, id) DO UPDATE SET name = EXCLUDED.name",
                    rs.getString("kind"), rs.getInt("id"), rs.getString("name"));
            }
        }
    }

    private Result importFactors(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(PostgresFactorStore.FACTOR_DATASET, "factor.db:factors", checksum);
        long count = 0;
        String min = null, max = null;
        try {
            if (tableExists(conn, "precomputed_factors_v2")) {
                try (var stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT code, as_of, format_version, payload, "
                         + "available_count, factor_count FROM precomputed_factors_v2")) {
                    var batch = new ArrayList<Object[]>();
                    while (rs.next()) {
                        int fmt = rs.getInt("format_version");
                        if (fmt != FactorCompactCodec.FORMAT_VERSION) {
                            throw new IllegalStateException("不支持的 factor payload 版本 " + fmt);
                        }
                        LocalDate asOf = date(rs.getString("as_of"));
                        if (asOf == null) continue;
                        batch.add(new Object[]{rs.getString("code"), asOf, fmt, rs.getBytes("payload"),
                            rs.getInt("available_count"), rs.getInt("factor_count"), ingestId});
                        count++;
                        min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                        max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                        batch = flush("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                            + "available_count, factor_count, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
                    }
                    flushRemaining("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                        + "available_count, factor_count, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
                }
            }
            if (count == 0 && tableExists(conn, "precomputed_factors")) {
                // 旧 JSON 表：按需编码为 v2，避免 cloud 再保留 JSON 大表。
                try (var stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT code, as_of, factors_json, "
                         + "available_count FROM precomputed_factors")) {
                    var batch = new ArrayList<Object[]>();
                    while (rs.next()) {
                        LocalDate asOf = date(rs.getString("as_of"));
                        if (asOf == null) continue;
                        var factors = parseMap(rs.getString("factors_json"));
                        batch.add(new Object[]{rs.getString("code"), asOf,
                            FactorCompactCodec.FORMAT_VERSION, encode(CloudFactorCatalog.FACTOR, factors),
                            rs.getInt("available_count"), factors.size(), ingestId});
                        count++;
                        min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                        max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                        batch = flush("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                            + "available_count, factor_count, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
                    }
                    flushRemaining("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                        + "available_count, factor_count, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
                }
            }
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "预计算因子为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(PostgresFactorStore.FACTOR_DATASET, ingestId, version);
        return new Result(PostgresFactorStore.FACTOR_DATASET, ingestId, count, min, max);
    }

    private Result importTech(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(PostgresFactorStore.TECH_DATASET, "factor.db:tech", checksum);
        long count = 0;
        String min = null, max = null;
        try {
            if (tableExists(conn, "tech_indicators_v2")) {
                try (var stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT code, as_of, format_version, payload "
                         + "FROM tech_indicators_v2")) {
                    var batch = new ArrayList<Object[]>();
                    while (rs.next()) {
                        int fmt = rs.getInt("format_version");
                        if (fmt != FactorCompactCodec.FORMAT_VERSION) {
                            throw new IllegalStateException("不支持的 tech payload 版本 " + fmt);
                        }
                        LocalDate asOf = date(rs.getString("as_of"));
                        if (asOf == null) continue;
                        batch.add(new Object[]{rs.getString("code"), asOf, fmt,
                            rs.getBytes("payload"), ingestId});
                        count++;
                        min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                        max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                        batch = flush("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, "
                            + "ingest_id) VALUES (?, ?, ?, ?, ?)", batch);
                    }
                    flushRemaining("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, "
                        + "ingest_id) VALUES (?, ?, ?, ?, ?)", batch);
                }
            }
            if (count == 0 && tableExists(conn, "tech_indicators")) {
                try (var stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT code, as_of, indicators_json "
                         + "FROM tech_indicators")) {
                    var batch = new ArrayList<Object[]>();
                    while (rs.next()) {
                        LocalDate asOf = date(rs.getString("as_of"));
                        if (asOf == null) continue;
                        var map = parseMap(rs.getString("indicators_json"));
                        batch.add(new Object[]{rs.getString("code"), asOf,
                            FactorCompactCodec.FORMAT_VERSION,
                            encode(CloudFactorCatalog.TECH, map), ingestId});
                        count++;
                        min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                        max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                        batch = flush("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, "
                            + "ingest_id) VALUES (?, ?, ?, ?, ?)", batch);
                    }
                    flushRemaining("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, "
                        + "ingest_id) VALUES (?, ?, ?, ?, ?)", batch);
                }
            }
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "技术指标为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(PostgresFactorStore.TECH_DATASET, ingestId, version);
        return new Result(PostgresFactorStore.TECH_DATASET, ingestId, count, min, max);
    }

    private byte[] encode(String kind, Map<String, Double> map) {
        var byId = new HashMap<Integer, Double>();
        for (var e : map.entrySet()) {
            byId.put(catalog.idOf(kind, e.getKey()), e.getValue());
        }
        return FactorCompactCodec.encode(byId);
    }

    private static Map<String, Double> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            JsonObject obj = JsonUtils.parseObject(json);
            if (obj == null) return Map.of();
            var out = new HashMap<String, Double>();
            obj.toMap().forEach((k, v) -> {
                if (v instanceof Number n) out.put(k, n.doubleValue());
            });
            return out;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String caliber(Connection conn) throws Exception {
        if (!tableExists(conn, "app_meta")) return null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT v FROM app_meta WHERE k = 'caliber:factors'")) {
            return rs.next() ? rs.getString("v") : null;
        }
    }

    private ArrayList<Object[]> flush(String sql, ArrayList<Object[]> rows) {
        if (rows.size() >= 1000) {
            db.batch(sql).rowsRaw(rows.toArray(Object[][]::new)).execute();
            rows.clear();
        }
        return rows;
    }

    private void flushRemaining(String sql, ArrayList<Object[]> rows) {
        if (!rows.isEmpty()) {
            db.batch(sql).rowsRaw(rows.toArray(Object[][]::new)).execute();
            rows.clear();
        }
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(null, null, table, new String[]{"TABLE"})) {
            return rs.next();
        }
    }

    private static LocalDate date(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return LocalDate.parse(raw.length() > 10 ? raw.substring(0, 10) : raw); }
        catch (RuntimeException e) { return null; }
    }

    private static String sha256(Path path) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) digest.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("计算 SQLite 校验和失败: " + path, e);
        }
    }
}
