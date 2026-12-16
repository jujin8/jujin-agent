package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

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
 * 一次性 SQLite quote.db → Cloud PG 导入器。
 *
 * <p>避免重新从行情源全量拉取：bars / adj_factor / daily_universe 都从现有
 * SQLite 快照批量进入 staging，校验行数与日期范围后 promote。
 */
public final class QuoteSqliteImporter {

    public static final String BARS = CloudDatasets.BARS;
    public static final String ADJ_FACTOR = CloudDatasets.ADJ_FACTOR;
    public static final String DAILY_UNIVERSE = CloudDatasets.DAILY_UNIVERSE;

    public record Result(String dataset, long ingestId, long rowCount,
                         String minKey, String maxKey) {}

    private final Database db;
    private final CloudDataVersionStore versions;

    public QuoteSqliteImporter(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    public List<Result> importAndPromote(Path quoteDb, String dataVersion) {
        if (quoteDb == null || !Files.isRegularFile(quoteDb)) {
            throw new IllegalArgumentException("找不到 SQLite quote.db: " + quoteDb);
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("dataVersion 不得为空");
        }
        var out = new ArrayList<Result>();
        String checksum = sha256(quoteDb);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + quoteDb.toAbsolutePath())) {
            if (tableExists(conn, "bars")) {
                var r = importBars(conn, checksum, dataVersion);
                if (r != null) out.add(r);
            }
            if (tableExists(conn, "adj_factor")) {
                var r = importAdjFactor(conn, checksum, dataVersion);
                if (r != null) out.add(r);
            }
            if (tableExists(conn, "daily_universe")) {
                var r = importUniverse(conn, checksum, dataVersion);
                if (r != null) out.add(r);
            }
        } catch (Exception e) {
            throw new IllegalStateException("导入 quote.db 失败: " + e.getMessage(), e);
        }
        return List.copyOf(out);
    }

    private Result importBars(Connection conn, String checksum, String version) throws Exception {
        // 首次导入前先建立覆盖源数据范围的年分区；default 分区只作兜底。
        try (var range = conn.createStatement();
             ResultSet rs = range.executeQuery("SELECT MIN(d) AS min_d, MAX(d) AS max_d FROM bars")) {
            if (rs.next() && rs.getObject("min_d") != null) {
                ensureYearPartitions(rs.getInt("min_d"), rs.getInt("max_d"));
            }
        }
        long ingestId = versions.begin(BARS, "quote.db:bars", checksum);
        long count = 0;
        LocalDate min = null, max = null;
        boolean sourceLots = sourceVolumeLots(conn);
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, period, is_index, d, o, h, l, c, v, amt "
                 + "FROM bars")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                int epochDay = rs.getInt("d");
                if (epochDay <= 0) continue;
                LocalDate date = LocalDate.ofEpochDay(epochDay);
                int isIndex = rs.getInt("is_index");
                long volume = rs.getLong("v");
                double amount = rs.getDouble("amt");
                if (isIndex == 1) {
                    // 旧 local 库的指数 volume 是股；V102 之后的源库会在 app_meta
                    // 标记 volume_unit=lot。没有标记时按旧股口径 ÷100。
                    if (!sourceLots && volume >= 100) volume /= 100;
                    // 指数成交额没有可靠来源，历史“点位×成交量”估算值一律清零。
                    amount = 0;
                }
                batch.add(new Object[]{rs.getString("code"), "CN", rs.getString("period"),
                    isIndex, date, rs.getDouble("o"), rs.getDouble("h"),
                    rs.getDouble("l"), rs.getDouble("c"), volume, amount,
                    ingestId});
                count++;
                min = min == null || date.isBefore(min) ? date : min;
                max = max == null || date.isAfter(max) ? date : max;
                batch = flush("INSERT INTO cloud_bars(code, market, period, is_index, d, o, h, l, c, "
                    + "v, amt, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_bars(code, market, period, is_index, d, o, h, l, c, "
                + "v, amt, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "bars 为空");
            return null;
        }
        versions.loaded(ingestId, count, min.toString(), max.toString());
        versions.promote(BARS, ingestId, version);
        return new Result(BARS, ingestId, count, min.toString(), max.toString());
    }

    private Result importAdjFactor(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(ADJ_FACTOR, "quote.db:adj_factor", checksum);
        long count = 0;
        LocalDate min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, d, factor FROM adj_factor")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                int epochDay = rs.getInt("d");
                if (epochDay <= 0) continue;
                LocalDate date = LocalDate.ofEpochDay(epochDay);
                batch.add(new Object[]{rs.getString("code"), "CN", date,
                    rs.getDouble("factor"), ingestId});
                count++;
                min = min == null || date.isBefore(min) ? date : min;
                max = max == null || date.isAfter(max) ? date : max;
                batch = flush("INSERT INTO cloud_adj_factor(code, market, d, factor, ingest_id) "
                    + "VALUES (?, ?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_adj_factor(code, market, d, factor, ingest_id) "
                + "VALUES (?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "adj_factor 为空");
            return null;
        }
        versions.loaded(ingestId, count, min.toString(), max.toString());
        versions.promote(ADJ_FACTOR, ingestId, version);
        return new Result(ADJ_FACTOR, ingestId, count, min.toString(), max.toString());
    }

    private Result importUniverse(Connection conn, String checksum, String version) throws Exception {
        long ingestId = versions.begin(DAILY_UNIVERSE, "quote.db:daily_universe", checksum);
        long count = 0;
        LocalDate min = null, max = null;
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, as_of, is_st, tradeable, liquid "
                 + "FROM daily_universe")) {
            var batch = new ArrayList<Object[]>();
            while (rs.next()) {
                LocalDate date = date(rs.getString("as_of"));
                if (date == null) continue;
                batch.add(new Object[]{rs.getString("code"), "CN", date,
                    rs.getInt("is_st"), rs.getInt("tradeable"), rs.getInt("liquid"), ingestId});
                count++;
                min = min == null || date.isBefore(min) ? date : min;
                max = max == null || date.isAfter(max) ? date : max;
                batch = flush("INSERT INTO cloud_daily_universe(code, market, as_of, is_st, "
                    + "tradeable, liquid, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
            }
            flushRemaining("INSERT INTO cloud_daily_universe(code, market, as_of, is_st, "
                + "tradeable, liquid, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?)", batch);
        } catch (Exception e) {
            versions.failed(ingestId, e.toString());
            throw e;
        }
        if (count == 0) {
            versions.skipped(ingestId, "daily_universe 为空");
            return null;
        }
        versions.loaded(ingestId, count, min.toString(), max.toString());
        versions.promote(DAILY_UNIVERSE, ingestId, version);
        return new Result(DAILY_UNIVERSE, ingestId, count, min.toString(), max.toString());
    }

    private void ensureYearPartitions(int minEpochDay, int maxEpochDay) {
        int fromYear = LocalDate.ofEpochDay(minEpochDay).getYear();
        int toYear = LocalDate.ofEpochDay(maxEpochDay).getYear();
        for (int year = fromYear; year <= toYear; year++) {
            String table = "cloud_bars_y" + year;
            final int y = year;
            db.transaction(() -> {
                db.query("SELECT pg_advisory_xact_lock(hashtext(?))", table).list(Row.class);
                var exists = db.query("SELECT to_regclass(?) AS t", table).one(Row.class)
                    .map(r -> r.asString("t")).orElse(null);
                if (exists != null) return;
                db.execute("CREATE TABLE IF NOT EXISTS " + table + " PARTITION OF cloud_bars "
                    + "FOR VALUES FROM ('" + y + "-01-01') TO ('" + (y + 1) + "-01-01')");
            });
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

    /**
     * 源 SQLite 是否已经声明成交量=手。
     *
     * <p>V102 之后的新库有 {@code app_meta.volume_unit=lot}；旧库没有该表/标记，
     * 指数行按股口径处理。只读源库，不修改它。
     */
    private static boolean sourceVolumeLots(Connection conn) {
        try (var stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                 "SELECT v FROM app_meta WHERE k = 'volume_unit' LIMIT 1")) {
            return rs.next() && com.jujin.agent.storage.port.QuoteUnits.isLot(rs.getString(1));
        } catch (Exception e) {
            return false;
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
