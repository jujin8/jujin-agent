package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.PostgresFactorStore;

import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.storage.contract.FactorCompactCodec;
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
import java.util.List;

/**
 * factor-archive/factor-YYYY.db → cloud 年度 archive dataset 导入。
 *
 * <p>每年一个 active dataset：
 * <pre>factor.archive.&lt;year&gt;</pre>
 * 同一年的因子和技术指标共用一个 ingest；reader 按 as_of 年份路由。
 */
public final class FactorArchiveImporter {

    public record Result(int year, String dataset, long ingestId, long rowCount,
                         LocalDate minDate, LocalDate maxDate) {}

    private final Database db;
    private final CloudDataVersionStore versions;

    public FactorArchiveImporter(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    public List<Result> importAndPromote(Path archiveDir, String dataVersion) {
        if (archiveDir == null || !Files.isDirectory(archiveDir)) {
            throw new IllegalArgumentException("找不到 factor archive 目录: " + archiveDir);
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("dataVersion 不得为空");
        }
        var manifest = FactorArchiveManifest.read(archiveDir.resolve("manifest.json"));
        var out = new ArrayList<Result>();
        for (var p : manifest.partitions()) {
            Path file = archiveDir.resolve(p.file());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException("归档分区不存在: " + file);
            }
            if (p.sizeBytes() > 0) {
                long actual;
                try { actual = Files.size(file); }
                catch (Exception e) { throw new IllegalStateException("读取归档大小失败: " + file, e); }
                if (actual != p.sizeBytes()) {
                    throw new IllegalStateException("归档分区大小与 manifest 不符: " + file);
                }
            }
            out.add(importPartition(file, p.year(), dataVersion));
        }
        return List.copyOf(out);
    }

    private Result importPartition(Path file, int year, String dataVersion) {
        String dataset = PostgresFactorStore.ARCHIVE_PREFIX + year;
        String checksum = sha256(file);
        long ingestId = versions.begin(dataset, file.toString(), checksum);
        long count = 0;
        LocalDate min = null, max = null;
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath())) {
            importCatalog(conn);
            var factor = importTable(conn, "precomputed_factors_v2", "cloud_factor_v2",
                true, ingestId, year);
            count += factor.count;
            min = earlier(min, factor.min);
            max = later(max, factor.max);
            if (tableExists(conn, "tech_indicators_v2")) {
                var tech = importTable(conn, "tech_indicators_v2", "cloud_tech_v2",
                    false, ingestId, year);
                count += tech.count;
                min = earlier(min, tech.min);
                max = later(max, tech.max);
            }
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw new IllegalStateException("导入归档分区失败 " + file + ": " + e.getMessage(), e);
        }
        if (count == 0) {
            // 空归档分区是可选的“没有数据”，不是失败：SKIPPED 才不会被巡检当成故障。
            versions.skipped(ingestId, "归档分区为空");
            return new Result(year, dataset, ingestId, 0, null, null);
        }
        versions.loaded(ingestId, count, String.valueOf(min), String.valueOf(max));
        versions.promote(dataset, ingestId, dataVersion + "-archive-" + year);
        return new Result(year, dataset, ingestId, count, min, max);
    }

    private TableResult importTable(Connection conn, String sourceTable, String targetTable,
                                    boolean factor, long ingestId, int year) throws Exception {
        if (!tableExists(conn, sourceTable)) return new TableResult(0, null, null);
        long count = 0;
        LocalDate min = null, max = null;
        String sql = factor
            ? "INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, available_count, "
                + "factor_count, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)"
            : "INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)";
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(factor
                 ? "SELECT code, as_of, format_version, payload, available_count, factor_count "
                     + "FROM precomputed_factors_v2"
                 : "SELECT code, as_of, format_version, payload FROM tech_indicators_v2")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                LocalDate date = date(rs.getString("as_of"));
                if (date == null) continue;
                if (date.getYear() != year) {
                    throw new IllegalStateException("分区 " + year + " 含越界日期 " + date);
                }
                int fmt = rs.getInt("format_version");
                if (fmt != FactorCompactCodec.FORMAT_VERSION) {
                    throw new IllegalStateException("不支持的 factor payload 版本 " + fmt);
                }
                if (factor) {
                    batch.add(new Object[]{rs.getString("code"), date, fmt, rs.getBytes("payload"),
                        rs.getInt("available_count"), rs.getInt("factor_count"), ingestId});
                } else {
                    batch.add(new Object[]{rs.getString("code"), date, fmt,
                        rs.getBytes("payload"), ingestId});
                }
                count++;
                min = min == null || date.isBefore(min) ? date : min;
                max = max == null || date.isAfter(max) ? date : max;
                if (batch.size() >= 1000) {
                    db.batch(sql).rowsRaw(batch.toArray(Object[][]::new)).execute();
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) db.batch(sql).rowsRaw(batch.toArray(Object[][]::new)).execute();
        }
        return new TableResult(count, min, max);
    }

    private void importCatalog(Connection conn) throws Exception {
        if (!tableExists(conn, "factor_key_catalog")) return;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT kind, id, name FROM factor_key_catalog")) {
            while (rs.next()) {
                db.execute("INSERT INTO cloud_factor_key(kind, id, name) VALUES (?, ?, ?) "
                        + "ON CONFLICT (kind, id) DO UPDATE SET name = EXCLUDED.name",
                    rs.getString("kind"), rs.getInt("id"), rs.getString("name"));
            }
        }
    }

    private record TableResult(long count, LocalDate min, LocalDate max) {}

    private static LocalDate earlier(LocalDate a, LocalDate b) {
        return a == null ? b : b == null || a.isBefore(b) ? a : b;
    }

    private static LocalDate later(LocalDate a, LocalDate b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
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
            throw new IllegalStateException("计算归档校验和失败: " + path, e);
        }
    }
}
