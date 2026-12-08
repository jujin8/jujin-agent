package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.model.NewsArticle;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.agent.storage.port.NewsWritePort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

public final class PostgresNewsStore extends ReferenceReadSupport implements NewsPort, NewsWritePort {

    @Inject
    public PostgresNewsStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, List<NewsArticle> articles, LocalDate fetchDate) {
        if (articles == null || articles.isEmpty()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.NEWS, "live:news");
        db.transaction(() -> {
            for (NewsArticle a : articles) {
                if (a.date() == null) continue;
                String payload = "{\"date\":\"" + a.date()
                    + "\",\"title\":\"" + DataUtils.escapeJson(a.title())
                    + "\",\"text\":\"" + DataUtils.escapeJson(a.summary()) + "\"}";
                String id = UUID.nameUUIDFromBytes(payload.getBytes(StandardCharsets.UTF_8)).toString();
                db.execute("INSERT INTO cloud_news(code, as_of, id, payload, ingest_id) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (code, as_of, id, ingest_id) "
                        + "DO UPDATE SET payload = EXCLUDED.payload",
                    code, fetchDate, id, payload, ingestId);
            }
        });
    }

    @Override
    public Optional<LocalDate> latestDate(String code) {
        return active(CloudDatasets.NEWS).flatMap(id -> db.query(
                "SELECT MAX(as_of) AS d FROM cloud_news WHERE code = ? AND ingest_id = ?",
                code, id).one(Row.class).map(r -> r.asLocalDate("d")));
    }

    @Override
    public Optional<LocalDate> earliestDate(String code) {
        return active(CloudDatasets.NEWS).flatMap(id -> db.query(
                "SELECT MIN(as_of) AS d FROM cloud_news WHERE code = ? AND ingest_id = ?",
                code, id).one(Row.class).map(r -> r.asLocalDate("d")));
    }

    @Override
    public List<DatedLine> queryAll(String code) {
        var id = active(CloudDatasets.NEWS);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<DatedLine>();
        for (Row row : db.query("SELECT payload FROM cloud_news WHERE code = ? AND ingest_id = ? "
            + "ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null || obj.getString("date") == null) continue;
                out.add(new DatedLine(LocalDate.parse(obj.getString("date")),
                    obj.getString("title") + " — " + obj.getString("text")));
            } catch (RuntimeException ignored) {}
        }
        out.sort(Comparator.comparing(DatedLine::date));
        return List.copyOf(out);
    }
}
