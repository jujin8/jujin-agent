package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.port.FundFlowPort;
import com.jujin.agent.storage.port.FundFlowWritePort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

public final class PostgresFundFlowStore extends ReferenceReadSupport
    implements FundFlowPort, FundFlowWritePort {

    @Inject
    public PostgresFundFlowStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.FUNDFLOW, "live:fundflow");
        var payload = JsonUtils.toJson(Map.of("date", date.toString(), "content", content));
        db.execute("INSERT INTO cloud_fundflow(code, as_of, payload, ingest_id) "
                + "VALUES (?, ?, ?, ?) ON CONFLICT (code, as_of, ingest_id) "
                + "DO UPDATE SET payload = EXCLUDED.payload", code, date, payload, ingestId);
    }

    @Override
    public List<DatedLine> queryAll(String code) {
        var id = active(CloudDatasets.FUNDFLOW);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<DatedLine>();
        for (Row row : db.query("SELECT payload FROM cloud_fundflow WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null || obj.getString("date") == null) continue;
                out.add(new DatedLine(LocalDate.parse(obj.getString("date")),
                    obj.getString("content")));
            } catch (RuntimeException ignored) {}
        }
        out.sort(Comparator.comparing(DatedLine::date));
        return List.copyOf(out);
    }
}
