package com.jujin.agent.cloud.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 公共数据 ingest 生命周期清理。
 *
 * <p>每个 dataset 保留 active + 最近 N 个历史 ingest。旧 ingest 的业务行与
 * cloud_data_ingest 账本一起删除，避免 staging/历史版本无限增长。
 */
public final class CloudDataRetention implements com.jujin.agent.runtime.maintenance.PublicDataMaintenancePort {

    public record DatasetResult(String dataset, int removedIngests, long removedRows) {}
    public record Result(boolean dryRun, int removedIngests, long removedRows,
                         List<DatasetResult> datasets) {}

    private record Binding(String dataset, List<String> tables) {
        Binding(String dataset, String table) { this(dataset, List.of(table)); }
    }

    private static final List<Binding> BINDINGS = List.of(
        new Binding("reference.fin_data", "cloud_fin_data"),
        new Binding(ReferencePayloadImporter.NEWS, "cloud_news"),
        new Binding(ReferencePayloadImporter.ANNOUNCEMENTS, "cloud_announcements"),
        new Binding(ReferencePayloadImporter.VALUATION, "cloud_valuation"),
        new Binding(ReferencePayloadImporter.MARGIN, "cloud_margin"),
        new Binding(ReferencePayloadImporter.FUNDFLOW, "cloud_fundflow"),
        new Binding(ReferencePayloadImporter.CONSENSUS, "cloud_consensus"),
        new Binding(ReferencePayloadImporter.SECTOR_SNAPSHOT, "cloud_sector_snapshot"),
        new Binding(ReferencePayloadImporter.SECTOR_HEAT, "cloud_sector_heat"),
        new Binding(QuoteSqliteImporter.BARS, "cloud_bars"),
        new Binding(QuoteSqliteImporter.ADJ_FACTOR, "cloud_adj_factor"),
        new Binding(QuoteSqliteImporter.DAILY_UNIVERSE, "cloud_daily_universe"),
        new Binding(PostgresFactorStore.FACTOR_DATASET, "cloud_factor_v2"),
        new Binding(PostgresFactorStore.TECH_DATASET, "cloud_tech_v2")
    );

    private final Database db;
    private final CloudDataVersionStore versions;

    @Inject
    public CloudDataRetention(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    /** 兼容入口：实际删除，返回删除 ingest 数。 */
    public int cleanup(int keepVersions) {
        return cleanup(keepVersions, false).removedIngests();
    }

    /** 每 dataset 保留 active + 最近 N 个 ingest；dryRun 只统计不删除。 */
    public Result cleanup(int keepVersions, boolean dryRun) {
        return cleanup(keepVersions, Map.of(), dryRun);
    }

    /** 按 dataset 覆盖保留版本数；未覆盖的 dataset 使用 defaultKeep。 */
    public Result cleanup(int defaultKeep, Map<String, Integer> overrides, boolean dryRun) {
        int fallback = Math.max(1, defaultKeep);
        var details = new ArrayList<DatasetResult>();
        for (Binding b : BINDINGS) {
            details.add(clean(b.dataset(), b.tables(),
                keepFor(b.dataset(), fallback, overrides), dryRun));
        }
        // factor archive dataset 是动态年份；同一年 ingest 同时含 factor/tech 两张表。
        for (String dataset : versions.datasets(PostgresFactorStore.ARCHIVE_PREFIX)) {
            details.add(clean(dataset, List.of("cloud_factor_v2", "cloud_tech_v2"),
                keepFor(dataset, fallback, overrides), dryRun));
        }
        return new Result(dryRun,
            details.stream().mapToInt(DatasetResult::removedIngests).sum(),
            details.stream().mapToLong(DatasetResult::removedRows).sum(),
            List.copyOf(details));
    }

    private static int keepFor(String dataset, int fallback, Map<String, Integer> overrides) {
        Integer v = overrides.get(dataset);
        return v == null ? fallback : Math.max(1, v);
    }

    /** 只清理指定 dataset，便于运维分批执行。 */
    public int cleanup(String dataset, int keepVersions) {
        var binding = BINDINGS.stream().filter(b -> b.dataset().equals(dataset)).findFirst();
        if (binding.isEmpty()) {
            if (dataset.startsWith(PostgresFactorStore.ARCHIVE_PREFIX)) {
                return clean(dataset, List.of("cloud_factor_v2", "cloud_tech_v2"),
                    Math.max(1, keepVersions), false).removedIngests();
            }
            throw new IllegalArgumentException("未登记的 dataset: " + dataset);
        }
        return clean(dataset, binding.get().tables(), Math.max(1, keepVersions), false).removedIngests();
    }

    private DatasetResult clean(String dataset, List<String> tables, int keep, boolean dryRun) {
        Long active = versions.active(dataset).map(CloudDataVersionStore.Active::ingestId)
            .orElse(null);
        var ingests = new ArrayList<Long>();
        for (Row r : db.query("SELECT ingest_id FROM cloud_data_ingest WHERE dataset = ? "
                + "ORDER BY ingest_id DESC", dataset).list(Row.class)) {
            ingests.add(r.asLong("ingest_id"));
        }
        var protectedIds = new HashSet<Long>();
        if (active != null) protectedIds.add(active);
        for (int i = 0; i < Math.min(keep, ingests.size()); i++) protectedIds.add(ingests.get(i));

        int removedIngests = 0;
        long removedRows = 0;
        for (Long id : ingests) {
            if (protectedIds.contains(id)) continue;
            long rows = 0;
            for (String table : tables) {
                rows += db.query("SELECT COUNT(*) AS n FROM " + table + " WHERE ingest_id = ?", id)
                    .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
            }
            removedIngests++;
            removedRows += rows;
            if (!dryRun) {
                db.transaction(() -> {
                    for (String table : tables) {
                        db.execute("DELETE FROM " + table + " WHERE ingest_id = ?", id);
                    }
                    db.execute("DELETE FROM cloud_data_ingest WHERE ingest_id = ?", id);
                });
            }
        }
        return new DatasetResult(dataset, removedIngests, removedRows);
    }
}
