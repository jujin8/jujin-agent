package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.agent.storage.port.SectorWritePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

public final class PostgresSectorStore extends ReferenceReadSupport
    implements SectorPort, SectorWritePort {

    @Inject
    public PostgresSectorStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String source, String type, LocalDate date, List<SectorEntry> sectors) {
        if (sectors == null || sectors.isEmpty()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.SECTOR_SNAPSHOT,
            "live:sector-snapshot");
        db.transaction(() -> {
            for (SectorEntry e : sectors) {
                db.execute("INSERT INTO cloud_sector_snapshot(source, type, as_of, name, "
                        + "change_pct, stock_count, leader, ingest_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (source, type, as_of, name, ingest_id) DO UPDATE SET "
                        + "change_pct = EXCLUDED.change_pct, stock_count = EXCLUDED.stock_count, "
                        + "leader = EXCLUDED.leader",
                    source, type, date, e.name(), e.changePct(), e.stockCount(), e.leader(), ingestId);
            }
        });
    }

    @Override
    public Optional<LocalDate> latestDate(String source, String type) {
        var id = active(CloudDatasets.SECTOR_SNAPSHOT);
        if (id.isEmpty()) return Optional.empty();
        return db.query("SELECT MAX(as_of) AS d FROM cloud_sector_snapshot "
                + "WHERE source = ? AND type = ? AND ingest_id = ?", source, type, id.get())
            .one(Row.class).map(r -> r.asLocalDate("d"));
    }

    @Override
    public List<SectorDay> query(String source, String type, LocalDate from, LocalDate to) {
        var id = active(CloudDatasets.SECTOR_SNAPSHOT);
        if (id.isEmpty()) return List.of();
        var sql = new StringBuilder("SELECT as_of, name, change_pct, stock_count, leader "
            + "FROM cloud_sector_snapshot WHERE source = ? AND type = ? AND ingest_id = ?");
        var args = new ArrayList<Object>();
        args.add(source);
        args.add(type);
        args.add(id.get());
        if (from != null) { sql.append(" AND as_of >= ?"); args.add(from); }
        if (to != null) { sql.append(" AND as_of <= ?"); args.add(to); }
        sql.append(" ORDER BY as_of ASC");
        var byDay = new LinkedHashMap<LocalDate, List<SectorEntry>>();
        for (Row r : db.query(sql.toString(), args.toArray()).list(Row.class)) {
            var d = r.asLocalDate("as_of");
            byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(new SectorEntry(
                r.asString("name"),
                r.asBigDecimal("change_pct") == null ? 0 : r.asBigDecimal("change_pct").doubleValue(),
                r.asInt("stock_count") == null ? 0 : r.asInt("stock_count"),
                r.asString("leader")));
        }
        var out = new ArrayList<SectorDay>();
        byDay.forEach((d, list) -> out.add(new SectorDay(d, List.copyOf(list))));
        return List.copyOf(out);
    }

    @Override
    public List<String[]> distinctSources() {
        var id = active(CloudDatasets.SECTOR_SNAPSHOT);
        if (id.isEmpty()) return List.of();
        return db.query("SELECT DISTINCT source, type FROM cloud_sector_snapshot "
                + "WHERE ingest_id = ? ORDER BY source, type", id.get()).list(Row.class).stream()
            .map(r -> new String[]{r.asString("source"), r.asString("type")})
            .toList();
    }

    @Override
    public String signature() {
        var id = active(CloudDatasets.SECTOR_SNAPSHOT);
        if (id.isEmpty()) return "";
        return db.query("SELECT COUNT(*) AS n, MAX(as_of) AS d FROM cloud_sector_snapshot "
                + "WHERE ingest_id = ?", id.get()).one(Row.class)
            .map(r -> {
                long n = r.asLong("n") == null ? 0 : r.asLong("n");
                String d = r.asString("d");
                return n <= 0 || d == null || d.isBlank() ? "" : n + "@" + d;
            })
            .orElse("");
    }
}
