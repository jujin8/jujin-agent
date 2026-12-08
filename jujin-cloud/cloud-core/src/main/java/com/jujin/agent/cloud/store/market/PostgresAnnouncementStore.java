package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.storage.model.Announcement;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.AnnouncementWritePort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class PostgresAnnouncementStore extends ReferenceReadSupport
    implements AnnouncementPort, AnnouncementWritePort {

    @Inject
    public PostgresAnnouncementStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, List<Announcement> announcements, LocalDate fetchDate) {
        if (announcements == null || announcements.isEmpty()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.ANNOUNCEMENTS, "live:announcements");
        db.transaction(() -> {
            for (Announcement a : announcements) {
                LocalDate date = a.date() != null ? a.date() : fetchDate;
                if (date == null) continue;
                String payload = "{\"date\":\"" + date
                    + "\",\"title\":\"" + DataUtils.escapeJson(a.title())
                    + "\",\"type\":\"" + DataUtils.escapeJson(a.typeName())
                    + "\",\"pdf\":\"" + DataUtils.escapeJson(a.pdfUrl() != null ? a.pdfUrl() : "")
                    + "\"}";
                String id = UUID.nameUUIDFromBytes(payload.getBytes(StandardCharsets.UTF_8)).toString();
                db.execute("INSERT INTO cloud_announcements(code, as_of, id, payload, ingest_id) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (code, as_of, id, ingest_id) "
                        + "DO UPDATE SET payload = EXCLUDED.payload",
                    code, date, id, payload, ingestId);
            }
        });
    }

    @Override
    public Optional<LocalDate> latestDate(String code) {
        return active(CloudDatasets.ANNOUNCEMENTS).flatMap(id -> db.query(
                "SELECT MAX(as_of) AS d FROM cloud_announcements WHERE code = ? AND ingest_id = ?",
                code, id).one(Row.class).map(r -> r.asLocalDate("d")));
    }

    @Override
    public Optional<LocalDate> earliestDate(String code) {
        return active(CloudDatasets.ANNOUNCEMENTS).flatMap(id -> db.query(
                "SELECT MIN(as_of) AS d FROM cloud_announcements WHERE code = ? AND ingest_id = ?",
                code, id).one(Row.class).map(r -> r.asLocalDate("d")));
    }

    @Override
    public List<Item> recent(String code, LocalDate since, LocalDate asOf) {
        var id = active(CloudDatasets.ANNOUNCEMENTS);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<Item>();
        for (Row row : db.query("SELECT payload FROM cloud_announcements WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null || obj.getString("date") == null) continue;
                LocalDate d = LocalDate.parse(obj.getString("date").substring(0, 10));
                LocalDate fromPdf = pdfDate(obj.getString("pdf"));
                if (fromPdf != null) d = fromPdf;
                if (d.isBefore(since) || d.isAfter(asOf)) continue;
                out.add(new Item(d, obj.getString("title"), obj.getString("type")));
            } catch (RuntimeException ignored) {}
        }
        out.sort(Comparator.comparing(Item::date));
        return List.copyOf(out);
    }
}
