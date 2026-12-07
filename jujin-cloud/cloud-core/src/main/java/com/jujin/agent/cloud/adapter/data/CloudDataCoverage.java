package com.jujin.agent.cloud.adapter.data;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresFactorStore;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.agent.cloud.store.ReferenceFinDataImporter;
import com.jujin.agent.cloud.store.ReferencePayloadImporter;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/** Cloud 公共数据覆盖度：只认 active ingest，不把 staging/历史版本算进来。 */
public final class CloudDataCoverage implements DataCoveragePort {

    private record Binding(String dataset, String table, String dateColumn) {}

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;

    @Inject
    public CloudDataCoverage(CloudDatabase database, CloudDataVersionStore versions) {
        this.database = database;
        this.versions = versions;
    }

    @Override public Coverage coverage(Dataset dataset) {
        var binding = switch (dataset) {
            case QUOTE -> new Binding(QuoteSqliteImporter.BARS, "cloud_bars", "d");
            case FUNDAMENTAL -> new Binding(ReferenceFinDataImporter.DATASET,
                "cloud_fin_data", "report_date");
            case FACTOR -> new Binding(PostgresFactorStore.FACTOR_DATASET,
                "cloud_factor_v2", "as_of");
            case EVENT -> new Binding(ReferencePayloadImporter.NEWS, "cloud_news", "as_of");
            case SNAPSHOT -> new Binding(ReferencePayloadImporter.VALUATION,
                "cloud_valuation", "as_of");
        };
        var active = versions.active(binding.dataset());
        if (active.isEmpty()) return new Coverage(dataset, 0, 0, null);
        try {
            var row = database.db().query("SELECT COUNT(*) AS rows, "
                    + "COUNT(DISTINCT code) AS codes, MAX(" + binding.dateColumn() + ") AS latest "
                    + "FROM " + binding.table() + " WHERE ingest_id = ?", active.get().ingestId())
                .one(Row.class).orElse(null);
            if (row == null) return new Coverage(dataset, 0, 0, null);
            LocalDate latest = row.raw("latest") == null ? null : row.asLocalDate("latest");
            return new Coverage(dataset, row.asLong("rows"), row.asLong("codes"), latest);
        } catch (RuntimeException e) {
            return new Coverage(dataset, 0, 0, null);
        }
    }
}
