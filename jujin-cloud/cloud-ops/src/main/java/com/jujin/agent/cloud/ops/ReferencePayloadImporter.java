package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.freeway.db.Database;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次性把 reference.db 的 JSON payload / 板块表导入 Cloud PG staging。
 *
 * <p>每张表独立 ingest/version；reader 只读 active ingest。
 * fin_data 由 {@link ReferenceFinDataImporter} 负责，本类不重复处理。
 */
public final class ReferencePayloadImporter {

    public record Result(String dataset, long ingestId, long rowCount,
                         String minKey, String maxKey) {}

    public static final String NEWS = CloudDatasets.NEWS;
    public static final String ANNOUNCEMENTS = CloudDatasets.ANNOUNCEMENTS;
    public static final String VALUATION = CloudDatasets.VALUATION;
    public static final String MARGIN = CloudDatasets.MARGIN;
    public static final String FUNDFLOW = CloudDatasets.FUNDFLOW;
    public static final String CONSENSUS = CloudDatasets.CONSENSUS;
    public static final String SECTOR_SNAPSHOT = CloudDatasets.SECTOR_SNAPSHOT;
    public static final String SECTOR_HEAT = CloudDatasets.SECTOR_HEAT;

    private final Database db;
    private final CloudDataVersionStore versions;

    public ReferencePayloadImporter(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    public List<Result> importAndPromote(Path sqliteFile, String dataVersion) {
        if (sqliteFile == null || !Files.isRegularFile(sqliteFile)) {
            throw new IllegalArgumentException("找不到 SQLite reference.db: " + sqliteFile);
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("dataVersion 不得为空");
        }
        String checksum = sha256(sqliteFile);
        var out = new ArrayList<Result>();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + sqliteFile.toAbsolutePath())) {
            if (tableExists(conn, "news")) { var r = importNews(conn, checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "announcements")) { var r = importAnnouncements(conn, checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "valuation")) { var r = importPayload(conn, "valuation", VALUATION,
                "cloud_valuation", checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "margin")) { var r = importPayload(conn, "margin", MARGIN,
                "cloud_margin", checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "fundflow")) { var r = importPayload(conn, "fundflow", FUNDFLOW,
                "cloud_fundflow", checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "consensus")) { var r = importPayload(conn, "consensus", CONSENSUS,
                "cloud_consensus", checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "sector_snapshot")) { var r = importSectorSnapshot(conn, checksum, dataVersion); if (r != null) out.add(r); }
            if (tableExists(conn, "sector_heat")) { var r = importSectorHeat(conn, checksum, dataVersion); if (r != null) out.add(r); }
        } catch (Exception e) {
            throw new IllegalStateException("导入 reference payload 失败: " + e.getMessage(), e);
        }
        return List.copyOf(out);
    }

    private Result importNews(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(NEWS, "reference.db:news", checksum);
        long count = 0;
        String min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, as_of, id, payload FROM news")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                var asOf = date(rs.getString("as_of"));
                if (asOf == null) continue;
                batch.add(new Object[]{rs.getString("code"), asOf, rs.getString("id"),
                    rs.getString("payload"), ingestId});
                count++;
                min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                batch = flush("INSERT INTO cloud_news(code, as_of, id, payload, ingest_id) "
                    + "VALUES (?, ?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_news(code, as_of, id, payload, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "news 为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(NEWS, ingestId, version);
        return new Result(NEWS, ingestId, count, min, max);
    }

    private Result importAnnouncements(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(ANNOUNCEMENTS, "reference.db:announcements", checksum);
        long count = 0;
        String min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, as_of, id, payload FROM announcements")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                var asOf = date(rs.getString("as_of"));
                if (asOf == null) continue;
                batch.add(new Object[]{rs.getString("code"), asOf, rs.getString("id"),
                    rs.getString("payload"), ingestId});
                count++;
                min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                batch = flush("INSERT INTO cloud_announcements(code, as_of, id, payload, ingest_id) "
                    + "VALUES (?, ?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_announcements(code, as_of, id, payload, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "announcements 为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(ANNOUNCEMENTS, ingestId, version);
        return new Result(ANNOUNCEMENTS, ingestId, count, min, max);
    }

    private Result importPayload(Connection conn, String sourceTable, String dataset,
                                 String targetTable, String checksum, String version) throws Exception {
        long ingestId = versions.begin(dataset, "reference.db:" + sourceTable, checksum);
        long count = 0;
        String min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                 "SELECT code, as_of, payload FROM " + sourceTable)) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                var asOf = date(rs.getString("as_of"));
                if (asOf == null) continue;
                batch.add(new Object[]{rs.getString("code"), asOf,
                    rs.getString("payload"), ingestId});
                count++;
                min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                batch = flush("INSERT INTO " + targetTable
                    + "(code, as_of, payload, ingest_id) VALUES (?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO " + targetTable
                + "(code, as_of, payload, ingest_id) VALUES (?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, sourceTable + " 为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(dataset, ingestId, version);
        return new Result(dataset, ingestId, count, min, max);
    }

    private Result importSectorSnapshot(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(SECTOR_SNAPSHOT, "reference.db:sector_snapshot", checksum);
        long count = 0;
        String min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT source, type, as_of, name, change_pct, "
                 + "stock_count, leader FROM sector_snapshot")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                var asOf = date(rs.getString("as_of"));
                if (asOf == null) continue;
                batch.add(new Object[]{rs.getString("source"), rs.getString("type"), asOf,
                    rs.getString("name"), number(rs.getObject("change_pct")),
                    rs.getObject("stock_count"), rs.getString("leader"), ingestId});
                count++;
                min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                batch = flush("INSERT INTO cloud_sector_snapshot(source, type, as_of, name, "
                    + "change_pct, stock_count, leader, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    batch);
            }
            flushRemaining("INSERT INTO cloud_sector_snapshot(source, type, as_of, name, "
                + "change_pct, stock_count, leader, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "sector_snapshot 为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(SECTOR_SNAPSHOT, ingestId, version);
        return new Result(SECTOR_SNAPSHOT, ingestId, count, min, max);
    }

    private Result importSectorHeat(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(SECTOR_HEAT, "reference.db:sector_heat", checksum);
        long count = 0;
        String min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT as_of, payload FROM sector_heat")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                var asOf = date(rs.getString("as_of"));
                if (asOf == null) continue;
                batch.add(new Object[]{asOf, rs.getString("payload"), ingestId});
                count++;
                min = min == null || asOf.toString().compareTo(min) < 0 ? asOf.toString() : min;
                max = max == null || asOf.toString().compareTo(max) > 0 ? asOf.toString() : max;
                batch = flush("INSERT INTO cloud_sector_heat(as_of, payload, ingest_id) "
                    + "VALUES (?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_sector_heat(as_of, payload, ingest_id) "
                + "VALUES (?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "sector_heat 为空");
            return null;
        }
        versions.loaded(ingestId, count, min, max);
        versions.promote(SECTOR_HEAT, ingestId, version);
        return new Result(SECTOR_HEAT, ingestId, count, min, max);
    }

    private void flushRemaining(String sql, ArrayList<Object[]> rows) {
        if (!rows.isEmpty()) {
            db.batch(sql).rowsRaw(rows.toArray(Object[][]::new)).execute();
            rows.clear();
        }
    }

    private ArrayList<Object[]> flush(String sql, ArrayList<Object[]> rows) {
        if (rows.size() >= 1000) {
            db.batch(sql).rowsRaw(rows.toArray(Object[][]::new)).execute();
            rows.clear();
        }
        return rows;
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(null, null, table, new String[]{"TABLE"})) {
            return rs.next();
        }
    }

    private static Double number(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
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
