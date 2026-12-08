package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.market.client.MarginClient;
import com.jujin.agent.market.port.MarginWritePort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

public final class PostgresMarginStore extends ReferenceReadSupport
    implements MarginPort, MarginWritePort {

    @Inject
    public PostgresMarginStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, List<MarginRecord> rows) {
        if (rows == null || rows.isEmpty()) return;
        String text = MarginClient.format(code, rows);
        long ingestId = ensureLiveIngest(CloudDatasets.MARGIN, "live:margin");
        db.transaction(() -> {
            for (var r : rows) {
                var m = new LinkedHashMap<String, Object>();
                m.put("date", r.date().toString());
                m.put("financeBal", r.financeBal());
                m.put("financeBuy", r.financeBuy());
                m.put("financeNetBuy", r.financeNetBuy());
                m.put("financeNetBuy3D", r.financeNetBuy3D());
                m.put("financeNetBuy5D", r.financeNetBuy5D());
                m.put("financeNetBuy10D", r.financeNetBuy10D());
                m.put("ratioPct", r.ratioPct());
                m.put("secBal", r.secBal());
                if (!text.isEmpty()) m.put("text", text);
                db.execute("INSERT INTO cloud_margin(code, as_of, payload, ingest_id) "
                        + "VALUES (?, ?, ?, ?) ON CONFLICT (code, as_of, ingest_id) "
                        + "DO UPDATE SET payload = EXCLUDED.payload",
                    code, r.date(), JsonUtils.toJson(m), ingestId);
            }
        });
    }

    @Override
    public List<String> queryText(String code, LocalDate asOf) {
        var id = active(CloudDatasets.MARGIN);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<String>();
        for (Row row : db.query("SELECT payload FROM cloud_margin WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                String text = obj == null ? null : obj.getString("text");
                String ds = obj == null ? null : obj.getString("date");
                if (text == null || text.isBlank() || ds == null) continue;
                if (LocalDate.parse(ds).isAfter(asOf)) continue;
                out.add(text);
            } catch (RuntimeException ignored) {}
        }
        return List.copyOf(out);
    }

    @Override
    public List<MarginRecord> query(String code, LocalDate asOf) {
        var id = active(CloudDatasets.MARGIN);
        if (id.isEmpty()) return List.of();
        var out = new ArrayList<MarginRecord>();
        for (Row row : db.query("SELECT payload FROM cloud_margin WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null) continue;
                LocalDate d = LocalDate.parse(obj.getString("date"));
                if (d.isAfter(asOf)) continue;
                out.add(new MarginRecord(d, bd(obj, "financeBal"), bd(obj, "financeBuy"),
                    bd(obj, "financeNetBuy"), bd(obj, "financeNetBuy3D"),
                    bd(obj, "financeNetBuy5D"), bd(obj, "financeNetBuy10D"),
                    bd(obj, "ratioPct"), bd(obj, "secBal")));
            } catch (RuntimeException ignored) {}
        }
        out.sort(Comparator.comparing(MarginRecord::date));
        return List.copyOf(out);
    }
}
