package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusWritePort;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.Snapshot;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

public final class PostgresConsensusStore extends ReferenceReadSupport
    implements ConsensusPort, ConsensusWritePort {

    @Inject
    public PostgresConsensusStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, LocalDate fetchDate, List<ConsensusRecord> records) {
        if (records == null || records.isEmpty()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.CONSENSUS, "live:consensus");
        db.transaction(() -> {
            for (ConsensusRecord r : records) {
                var m = new LinkedHashMap<String, Object>();
                m.put("date", fetchDate.toString());
                m.put("fiscalYear", r.fiscalYear());
                m.put("analystCount", r.analystCount());
                m.put("eps", r.eps());
                m.put("pe", r.pe());
                m.put("peg", r.peg());
                db.execute("INSERT INTO cloud_consensus(code, as_of, payload, ingest_id) "
                        + "VALUES (?, ?, ?, ?) ON CONFLICT (code, as_of, ingest_id) "
                        + "DO UPDATE SET payload = EXCLUDED.payload",
                    code, fetchDate, JsonUtils.toJson(m), ingestId);
            }
        });
    }

    @Override
    public List<Snapshot> querySnapshots(String code, LocalDate asOf) {
        var id = active(CloudDatasets.CONSENSUS);
        if (id.isEmpty()) return List.of();
        var byDate = new LinkedHashMap<LocalDate, LinkedHashMap<String, ConsensusRecord>>();
        for (Row row : db.query("SELECT payload FROM cloud_consensus WHERE code = ? "
            + "AND ingest_id = ? ORDER BY as_of", code, id.get()).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null || obj.getString("date") == null) continue;
                LocalDate d = LocalDate.parse(obj.getString("date"));
                if (d.isAfter(asOf)) continue;
                Integer fy = obj.getInt("fiscalYear");
                Integer cnt = obj.getInt("analystCount");
                String key = fy != null ? String.valueOf(fy) : "?";
                byDate.computeIfAbsent(d, k -> new LinkedHashMap<>()).put(key,
                    new ConsensusRecord(fy != null ? String.valueOf(fy) : null,
                        cnt != null ? cnt : 0, dbl(obj.getBigDecimal("eps")),
                        dbl(obj.getBigDecimal("pe")), dbl(obj.getBigDecimal("peg"))));
            } catch (RuntimeException ignored) {}
        }
        var out = new ArrayList<Snapshot>();
        for (var e : byDate.entrySet()) {
            var records = new ArrayList<>(e.getValue().values());
            records.sort(Comparator.comparing(ConsensusRecord::fiscalYear));
            out.add(new Snapshot(e.getKey(), List.copyOf(records)));
        }
        return List.copyOf(out);
    }
}
