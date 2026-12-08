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
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.HexFormat;

/**
 * 一次性 SQLite reference.db.fin_data → cloud PG staging 导入器。
 *
 * <p>这是公共数据版本化迁移的第一块：先导入可复用的财报历史，避免 cloud
 * 初次上线重新从外部源全量回填。导入完成前不会切换 active version。
 */
public final class ReferenceFinDataImporter {

    public static final String DATASET = CloudDatasets.FIN_DATA;

    public record Result(long ingestId, String dataVersion, long rowCount,
                         LocalDate minDate, LocalDate maxDate) {}

    private final Database db;
    private final CloudDataVersionStore versions;

    public ReferenceFinDataImporter(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    public Result importAndPromote(Path sqliteFile, String dataVersion) {
        if (sqliteFile == null || !Files.isRegularFile(sqliteFile)) {
            throw new IllegalArgumentException("找不到 SQLite reference.db: " + sqliteFile);
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("dataVersion 不得为空");
        }
        String checksum = sha256(sqliteFile);
        long ingestId = versions.begin(DATASET, sqliteFile.toString(), checksum);
        long count = 0;
        LocalDate min = null, max = null;
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + sqliteFile.toAbsolutePath());
             var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                 SELECT code, report_date, announce_date, revenue, net_profit, roe, eps, bps,
                        gross_margin, net_margin, debt_ratio, current_ratio,
                        revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
                   FROM fin_data
                 """)) {
            while (rs.next()) {
                String code = rs.getString("code");
                LocalDate reportDate = date(rs.getString("report_date"));
                if (code == null || reportDate == null) continue;
                LocalDate announceDate = date(rs.getString("announce_date"));
                db.execute("INSERT INTO cloud_fin_data(code, report_date, announce_date, "
                        + "revenue, net_profit, roe, eps, bps, gross_margin, net_margin, "
                        + "debt_ratio, current_ratio, revenue_yoy, profit_yoy, op_cf_ps, "
                        + "total_assets, total_equity, ingest_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    code, reportDate, announceDate,
                    number(rs.getObject("revenue")), number(rs.getObject("net_profit")),
                    number(rs.getObject("roe")), number(rs.getObject("eps")),
                    number(rs.getObject("bps")), number(rs.getObject("gross_margin")),
                    number(rs.getObject("net_margin")), number(rs.getObject("debt_ratio")),
                    number(rs.getObject("current_ratio")), number(rs.getObject("revenue_yoy")),
                    number(rs.getObject("profit_yoy")), number(rs.getObject("op_cf_ps")),
                    number(rs.getObject("total_assets")), number(rs.getObject("total_equity")),
                    ingestId);
                count++;
                min = min == null || reportDate.isBefore(min) ? reportDate : min;
                max = max == null || reportDate.isAfter(max) ? reportDate : max;
            }
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw new IllegalStateException("导入 reference.fin_data 失败: " + e.getMessage(), e);
        }
        if (count == 0) {
            versions.skipped(ingestId, "fin_data 为空");
            throw new IllegalStateException("reference.db.fin_data 为空，拒绝 promote");
        }
        versions.loaded(ingestId, count, String.valueOf(min), String.valueOf(max));
        versions.promote(DATASET, ingestId, dataVersion);
        return new Result(ingestId, dataVersion, count, min, max);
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
