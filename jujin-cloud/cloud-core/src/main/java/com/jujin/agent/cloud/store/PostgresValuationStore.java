package com.jujin.agent.cloud.store;

import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.market.client.ValuationWritePort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

public final class PostgresValuationStore extends ReferenceReadSupport
    implements ValuationPort, ValuationWritePort {

    @Inject
    public PostgresValuationStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, List<ValuationClient.Valuation> rows) {
        if (rows == null || rows.isEmpty()) return;
        long ingestId = ensureLiveIngest(ReferencePayloadImporter.VALUATION, "live:valuation");
        db.transaction(() -> {
            for (var r : rows) {
                var m = new LinkedHashMap<String, Object>();
                m.put("date", r.date().toString());
                m.put("peTtm", r.peTtm());
                m.put("pbMrq", r.pbMrq());
                m.put("psTtm", r.psTtm());
                m.put("pcfOcfTtm", r.pcfOcfTtm());
                m.put("totalMcap", r.totalMcap());
                db.execute("INSERT INTO cloud_valuation(code, as_of, payload, ingest_id) "
                        + "VALUES (?, ?, ?, ?) ON CONFLICT (code, as_of, ingest_id) "
                        + "DO UPDATE SET payload = EXCLUDED.payload",
                    code, r.date(), JsonUtils.toJson(m), ingestId);
            }
        });
    }

    @Override
    public List<ValuationRecord> query(String code, LocalDate asOf) {
        var id = active(ReferencePayloadImporter.VALUATION);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<ValuationRecord>();
        for (Row row : db.query("SELECT payload FROM cloud_valuation WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null) continue;
                LocalDate d = LocalDate.parse(obj.getString("date"));
                if (d.isAfter(asOf)) continue;
                out.add(new ValuationRecord(d, bd(obj, "peTtm"), bd(obj, "pbMrq"),
                    bd(obj, "psTtm"), bd(obj, "pcfOcfTtm"), bd(obj, "totalMcap")));
            } catch (RuntimeException ignored) {}
        }
        out.sort(Comparator.comparing(ValuationRecord::date));
        return List.copyOf(out);
    }
}
