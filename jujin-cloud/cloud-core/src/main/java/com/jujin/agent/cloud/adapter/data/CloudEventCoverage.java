package com.jujin.agent.cloud.adapter.data;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.ReferencePayloadImporter;
import com.jujin.agent.storage.port.EventCoveragePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** Cloud 事件表覆盖度：按 active ingest 统计行数、股票数与日期范围。 */
public final class CloudEventCoverage implements EventCoveragePort {

    private static final Map<String, String> TABLES = Map.of(
        "news", "cloud_news",
        "announcements", "cloud_announcements",
        "valuation", "cloud_valuation",
        "margin", "cloud_margin",
        "fundflow", "cloud_fundflow",
        "consensus", "cloud_consensus");

    private static final Map<String, String> DATASETS = Map.of(
        "news", ReferencePayloadImporter.NEWS,
        "announcements", ReferencePayloadImporter.ANNOUNCEMENTS,
        "valuation", ReferencePayloadImporter.VALUATION,
        "margin", ReferencePayloadImporter.MARGIN,
        "fundflow", ReferencePayloadImporter.FUNDFLOW,
        "consensus", ReferencePayloadImporter.CONSENSUS);

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;

    @Inject
    public CloudEventCoverage(CloudDatabase database, CloudDataVersionStore versions) {
        this.database = database;
        this.versions = versions;
    }

    @Override
    public Coverage coverage(String table) {
        if (table == null || !TABLES.containsKey(table)) {
            throw new IllegalArgumentException("未登记的表: " + table);
        }
        var active = versions.active(DATASETS.get(table));
        if (active.isEmpty()) return new Coverage(0, 0, null, null);
        var row = database.db().query("SELECT COUNT(*) AS n, COUNT(DISTINCT code) AS c, "
                + "MIN(as_of) AS mn, MAX(as_of) AS mx FROM " + TABLES.get(table)
                + " WHERE ingest_id = ?", active.get().ingestId())
            .one(Row.class).orElse(null);
        if (row == null) return new Coverage(0, 0, null, null);
        var rows = row.asLong("n");
        var codes = row.asLong("c");
        return new Coverage(rows == null ? 0 : rows, codes == null ? 0 : codes.intValue(),
            row.asLocalDate("mn"), row.asLocalDate("mx"));
    }
}
