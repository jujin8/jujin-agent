package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.storage.port.FactorMaintenancePort;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.FactorWriteSessionPort;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** cloud 共享预计算因子/技术指标存储。 */
public final class PostgresFactorStore implements FactorStorePort, FactorMaintenancePort,
    FactorWriteSessionPort {

    public static final String FACTOR_DATASET = "factor.precomputed";
    public static final String TECH_DATASET = "factor.tech";
    public static final String ARCHIVE_PREFIX = "factor.archive.";

    private final Database db;
    private final CloudDataVersionStore versions;
    private final CloudFactorCatalog catalog;
    private final ThreadLocal<SessionState> session = new ThreadLocal<>();

    private record SessionState(long factorIngest, long techIngest) {}
    private record Stats(long count, String min, String max) {}

    /** 测试/兼容构造：没有显式 version/catalog 时仍可读写 legacy 表。 */
    public PostgresFactorStore(CloudDatabase database) {
        this(database, new CloudDataVersionStore(database), new CloudFactorCatalog(database));
    }

    @Inject
    public PostgresFactorStore(CloudDatabase database, CloudDataVersionStore versions,
                               CloudFactorCatalog catalog) {
        this.db = database.db();
        this.versions = versions;
        this.catalog = catalog;
    }

    @Override
    public FactorWriteSessionPort.Session begin(String dataVersion) {
        if (session.get() != null) {
            throw new IllegalStateException("已有 factor 写入 session 未结束");
        }
        long factorIngest = versions.begin(FACTOR_DATASET,
            "precompute:" + dataVersion, null);
        long techIngest;
        try {
            techIngest = versions.begin(TECH_DATASET, "precompute:" + dataVersion, null);
        } catch (RuntimeException e) {
            versions.failed(factorIngest, e.toString());
            throw e;
        }
        var state = new SessionState(factorIngest, techIngest);
        session.set(state);
        return new FactorWriteSessionPort.Session() {
            @Override public void commit() {
                try {
                    promote(FACTOR_DATASET, "cloud_factor_v2", state.factorIngest, dataVersion);
                    promote(TECH_DATASET, "cloud_tech_v2", state.techIngest, dataVersion);
                } finally {
                    session.remove();
                }
            }
            @Override public void fail(Throwable cause) {
                try {
                    versions.failed(state.factorIngest, String.valueOf(cause));
                    versions.failed(state.techIngest, String.valueOf(cause));
                } finally {
                    session.remove();
                }
            }
            @Override public void runScoped(Runnable work) {
                // writer 线程等派生线程：临时绑定本会话（save/restore 调用线程原值），
                // 写入落到本次 staging ingest，而不是 active version。
                var prev = session.get();
                session.set(state);
                try {
                    work.run();
                } finally {
                    if (prev == null) session.remove(); else session.set(prev);
                }
            }
        };
    }

    private void promote(String dataset, String table, long ingestId, String dataVersion) {
        var stats = stats(table, ingestId);
        if (stats.count() == 0) {
            versions.failed(ingestId, "no rows written");
            return;
        }
        versions.loaded(ingestId, stats.count(), stats.min(), stats.max());
        versions.promote(dataset, ingestId, dataVersion);
    }

    private Stats stats(String table, long ingestId) {
        return db.query("SELECT COUNT(*) AS n, MIN(as_of) AS min_d, MAX(as_of) AS max_d FROM "
                + table + " WHERE ingest_id = ?", ingestId).one(Row.class)
            .map(r -> new Stats(r.asLong("n"), String.valueOf(r.asLocalDate("min_d")),
                String.valueOf(r.asLocalDate("max_d")))).orElse(new Stats(0, null, null));
    }

    /**
     * cloud 的逻辑数据版本：staging/promote 账本里的 active ingest 标识。
     *
     * <p>同一份数据重新导入会产生新的 ingestId；读取/checkpoint 不会改变它，因此
     * 比文件 mtime 更适合做评分缓存键。归档数据集也纳入，避免历史年份换版后复用旧分。
     */
    @Override
    public String dataVersion() {
        return "v" + DATA_VERSION
            + ":f=" + (versions.active(FACTOR_DATASET).isPresent()
                ? activeVersion(FACTOR_DATASET) : "legacy:" + legacyVersion("cloud_factor"))
            + ":t=" + (versions.active(TECH_DATASET).isPresent()
                ? activeVersion(TECH_DATASET) : "legacy:" + legacyVersion("cloud_tech"))
            + ":a=" + archiveVersions();
    }

    private String activeVersion(String dataset) {
        return versions.active(dataset)
            .map(a -> a.ingestId() + "@" + a.dataVersion())
            .orElse("none");
    }

    /** 没有 active ingest 时读 legacy 表的逻辑统计；不要退回 mtime。 */
    private String legacyVersion(String table) {
        try {
            var row = db.query("SELECT COUNT(*) AS n, MAX(computed_at) AS at FROM " + table)
                .one(Row.class).orElse(null);
            if (row == null) return "empty";
            return row.asLong("n") + "@" + row.asString("at");
        } catch (RuntimeException e) {
            return "unavailable";
        }
    }

    private String archiveVersions() {
        var parts = new java.util.ArrayList<String>();
        for (String dataset : versions.datasets(ARCHIVE_PREFIX)) {
            parts.add(dataset + "=" + activeVersion(dataset));
        }
        java.util.Collections.sort(parts);
        return String.join(",", parts);
    }

    @Override
    public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
        var ingest = active(FACTOR_DATASET);
        if (ingest.isPresent()) {
            var out = queryFactors(asOf, ingest.get());
            if (!out.isEmpty()) return out;
        }
        var archive = active(archiveDataset(asOf));
        if (archive.isPresent()) return queryFactors(asOf, archive.get());
        return legacyFactors(asOf);
    }

    @Override
    public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
        var ingest = active(TECH_DATASET);
        if (ingest.isPresent()) {
            var out = queryTech(asOf, ingest.get());
            if (!out.isEmpty()) return out;
        }
        var archive = active(archiveDataset(asOf));
        if (archive.isPresent()) return queryTech(asOf, archive.get());
        return legacyTech(asOf);
    }

    @Override
    public Map<String, Double> getFactors(String code, LocalDate asOf) {
        var ingest = active(FACTOR_DATASET);
        if (ingest.isPresent()) {
            var m = queryFactor(code, asOf, ingest.get());
            if (!m.isEmpty()) return m;
        }
        var archive = active(archiveDataset(asOf));
        if (archive.isPresent()) return queryFactor(code, asOf, archive.get());
        return legacyFactors(code, asOf);
    }

    @Override
    public List<LocalDate> availableDates() {
        var dates = new java.util.TreeSet<LocalDate>();
        var main = active(FACTOR_DATASET);
        if (main.isPresent()) addDates(dates, "cloud_factor_v2", main.get());
        else addDates(dates, "cloud_factor", null);
        for (String dataset : versions.datasets(ARCHIVE_PREFIX)) {
            active(dataset).ifPresent(id -> addDates(dates, "cloud_factor_v2", id));
        }
        return List.copyOf(dates);
    }

    @Override
    public Optional<LocalDate> latestAvailableDate() {
        return availableDates().stream().max(java.util.Comparator.naturalOrder());
    }

    @Override
    public long totalFactorCount() {
        var main = active(FACTOR_DATASET);
        long total = main.isPresent() ? count("cloud_factor_v2", main.get())
            : count("cloud_factor", null);
        for (String dataset : versions.datasets(ARCHIVE_PREFIX)) {
            var id = active(dataset);
            if (id.isPresent()) total += count("cloud_factor_v2", id.get());
        }
        return total;
    }

    private Map<String, Map<String, Double>> queryFactors(LocalDate asOf, long ingest) {
        var out = new LinkedHashMap<String, Map<String, Double>>();
        for (Row row : db.query("SELECT code, format_version, payload FROM cloud_factor_v2 "
                + "WHERE as_of = ? AND ingest_id = ?", asOf, ingest).list(Row.class)) {
            var decoded = decode(row, CloudFactorCatalog.FACTOR);
            if (decoded != null) out.put(row.asString("code"), decoded);
        }
        return out;
    }

    private Map<String, Map<String, Double>> queryTech(LocalDate asOf, long ingest) {
        var out = new LinkedHashMap<String, Map<String, Double>>();
        for (Row row : db.query("SELECT code, format_version, payload FROM cloud_tech_v2 "
                + "WHERE as_of = ? AND ingest_id = ?", asOf, ingest).list(Row.class)) {
            var decoded = decode(row, CloudFactorCatalog.TECH);
            if (decoded != null) out.put(row.asString("code"), decoded);
        }
        return out;
    }

    private Map<String, Double> queryFactor(String code, LocalDate asOf, long ingest) {
        return db.query("SELECT format_version, payload FROM cloud_factor_v2 "
                + "WHERE code = ? AND as_of = ? AND ingest_id = ?", code, asOf, ingest)
            .one(Row.class).map(r -> decode(r, CloudFactorCatalog.FACTOR))
            .filter(m -> m != null).orElse(Map.of());
    }

    private void addDates(java.util.Set<LocalDate> dates, String table, Long ingest) {
        var where = ingest == null ? "" : " WHERE ingest_id = ?";
        var args = ingest == null ? new Object[0] : new Object[]{ingest};
        for (Row row : db.query("SELECT DISTINCT as_of FROM " + table + where + " ORDER BY as_of", args)
                .list(Row.class)) {
            dates.add(row.asLocalDate("as_of"));
        }
    }

    private long count(String table, Long ingest) {
        var where = ingest == null ? "" : " WHERE ingest_id = ?";
        var args = ingest == null ? new Object[0] : new Object[]{ingest};
        return db.query("SELECT COUNT(*) AS n FROM " + table + where, args)
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
    }

    private static String archiveDataset(LocalDate asOf) {
        return ARCHIVE_PREFIX + asOf.getYear();
    }

    @Override
    public void upsertFactorsBatch(List<FactorRow> rows) {
        if (rows == null || rows.isEmpty()) return;
        var activeSession = session.get();
        long ingest = activeSession != null ? activeSession.factorIngest
            : active(FACTOR_DATASET).orElse(-1L);
        long now = System.currentTimeMillis();
        // catalog id 分配可能撞唯一键重试（autocommit）；必须在批量事务外先完成，
        // 否则事务内唯一键冲突会让 PostgreSQL 事务进入 25P02 无法继续。
        var encodedFactors = new Object[rows.size()];
        if (ingest > 0) {
            for (int i = 0; i < rows.size(); i++) {
                var factors = rows.get(i).factors() == null ? Map.<String, Double>of() : rows.get(i).factors();
                var byId = new HashMap<Integer, Double>();
                for (var e : factors.entrySet()) {
                    byId.put(catalog.idOf(CloudFactorCatalog.FACTOR, e.getKey()), e.getValue());
                }
                encodedFactors[i] = FactorCompactCodec.encode(byId);
            }
        }
        db.transaction(() -> {
            for (int i = 0; i < rows.size(); i++) {
                FactorRow row = rows.get(i);
                var factors = row.factors() == null ? Map.<String, Double>of() : row.factors();
                if (ingest > 0) {
                    db.execute("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                            + "available_count, factor_count, ingest_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (code, as_of, ingest_id) "
                            + "DO UPDATE SET format_version = EXCLUDED.format_version, "
                            + "payload = EXCLUDED.payload, available_count = EXCLUDED.available_count, "
                            + "factor_count = EXCLUDED.factor_count",
                        row.code(), row.asOf(), FactorCompactCodec.FORMAT_VERSION,
                        encodedFactors[i], row.availableCount(), factors.size(), ingest);
                } else {
                    db.execute("INSERT INTO cloud_factor(code, as_of, payload, available_count, "
                            + "factor_count, computed_at) VALUES (?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT (code, as_of) DO UPDATE SET payload = EXCLUDED.payload, "
                            + "available_count = EXCLUDED.available_count, "
                            + "factor_count = EXCLUDED.factor_count, computed_at = EXCLUDED.computed_at",
                        row.code(), row.asOf(), JsonUtils.toJson(factors),
                        row.availableCount(), factors.size(), now);
                }
            }
        });
    }

    @Override
    public void upsertTechBatch(List<TechRow> rows) {
        if (rows == null || rows.isEmpty()) return;
        var activeSession = session.get();
        long ingest = activeSession != null ? activeSession.techIngest
            : active(TECH_DATASET).orElse(-1L);
        long now = System.currentTimeMillis();
        var encodedTech = new Object[rows.size()];
        if (ingest > 0) {
            for (int i = 0; i < rows.size(); i++) {
                var map = decodeJsonMap(rows.get(i).indicatorsJson());
                var byId = new HashMap<Integer, Double>();
                for (var e : map.entrySet()) {
                    byId.put(catalog.idOf(CloudFactorCatalog.TECH, e.getKey()), e.getValue());
                }
                encodedTech[i] = FactorCompactCodec.encode(byId);
            }
        }
        db.transaction(() -> {
            for (int i = 0; i < rows.size(); i++) {
                TechRow row = rows.get(i);
                if (ingest > 0) {
                    db.execute("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, "
                            + "ingest_id) VALUES (?, ?, ?, ?, ?) "
                            + "ON CONFLICT (code, as_of, ingest_id) DO UPDATE SET "
                            + "format_version = EXCLUDED.format_version, payload = EXCLUDED.payload",
                        row.code(), row.asOf(), FactorCompactCodec.FORMAT_VERSION,
                        encodedTech[i], ingest);
                } else {
                    db.execute("INSERT INTO cloud_tech(code, as_of, payload, computed_at) "
                            + "VALUES (?, ?, ?, ?) ON CONFLICT (code, as_of) DO UPDATE SET "
                            + "payload = EXCLUDED.payload, computed_at = EXCLUDED.computed_at",
                        row.code(), row.asOf(), row.indicatorsJson(), now);
                }
            }
        });
    }

    @Override
    public void truncateAll() {
        var activeSession = session.get();
        if (activeSession != null) {
            // 只在本次 staging ingest 内清空，不能删掉旧 active version。
            db.transaction(() -> {
                db.execute("DELETE FROM cloud_factor_v2 WHERE ingest_id = ?", activeSession.factorIngest);
                db.execute("DELETE FROM cloud_tech_v2 WHERE ingest_id = ?", activeSession.techIngest);
            });
            return;
        }
        db.transaction(() -> {
            db.execute("DELETE FROM cloud_factor");
            db.execute("DELETE FROM cloud_tech");
            db.execute("DELETE FROM cloud_factor_v2");
            db.execute("DELETE FROM cloud_tech_v2");
        });
    }

    @Override
    public void truncateTech() {
        var activeSession = session.get();
        if (activeSession != null) {
            db.execute("DELETE FROM cloud_tech_v2 WHERE ingest_id = ?", activeSession.techIngest);
            return;
        }
        db.execute("DELETE FROM cloud_tech");
        db.execute("DELETE FROM cloud_tech_v2");
    }

    private Optional<Long> active(String dataset) {
        return versions.active(dataset).map(CloudDataVersionStore.Active::ingestId);
    }

    private Map<String, Double> decode(Row row, String kind) {
        try {
            int version = row.asInt("format_version");
            if (version != FactorCompactCodec.FORMAT_VERSION) return null;
            var names = catalog.names(kind);
            var out = new LinkedHashMap<String, Double>();
            for (var e : FactorCompactCodec.decode(row.asBytes("payload")).entrySet()) {
                String name = names.get(e.getKey());
                if (name == null) return null;
                out.put(name, e.getValue());
            }
            return Map.copyOf(out);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Map<String, Double>> legacyFactors(LocalDate asOf) {
        var out = new LinkedHashMap<String, Map<String, Double>>();
        for (Row row : db.query("SELECT code, payload FROM cloud_factor WHERE as_of = ?",
                asOf).list(Row.class)) {
            out.put(row.asString("code"), decodeDoubles(row.asString("payload")));
        }
        return out;
    }

    private Map<String, Double> legacyFactors(String code, LocalDate asOf) {
        return db.query("SELECT payload FROM cloud_factor WHERE code = ? AND as_of = ?",
                code, asOf).one(Row.class)
            .map(r -> decodeDoubles(r.asString("payload"))).orElse(Map.of());
    }

    private Map<String, Map<String, Double>> legacyTech(LocalDate asOf) {
        var out = new LinkedHashMap<String, Map<String, Double>>();
        for (Row row : db.query("SELECT code, payload FROM cloud_tech WHERE as_of = ?",
                asOf).list(Row.class)) {
            out.put(row.asString("code"), decodeDoubles(row.asString("payload")));
        }
        return out;
    }

    private static Map<String, Double> decodeJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            JsonObject object = JsonUtils.parseObject(json);
            if (object == null) return Map.of();
            var out = new LinkedHashMap<String, Double>();
            object.toMap().forEach((k, v) -> {
                if (v instanceof Number n) out.put(k, n.doubleValue());
            });
            return out;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static Map<String, Double> decodeDoubles(String json) {
        return decodeJsonMap(json);
    }
}
