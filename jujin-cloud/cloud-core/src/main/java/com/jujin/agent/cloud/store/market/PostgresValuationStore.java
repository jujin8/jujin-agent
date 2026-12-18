package com.jujin.agent.cloud.store.market;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.market.client.ValuationClient;
import com.jujin.agent.market.port.ValuationWritePort;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class PostgresValuationStore extends ReferenceReadSupport
    implements ValuationPort, ValuationWritePort {

    private volatile SnapshotCache snapshotCache;

    private record SnapshotCache(LocalDate requested, long ingestId, long revision,
                                 ValuationSnapshotPort.Snapshot snapshot) {}

    @Inject
    public PostgresValuationStore(CloudDatabase database, CloudDataVersionStore versions) {
        super(database, versions);
    }

    @Override
    public void append(String code, List<ValuationRecord> rows) {
        if (rows == null || rows.isEmpty()) return;
        long ingestId = ensureLiveIngest(CloudDatasets.VALUATION, "live:valuation");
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
        // 跨副本版本递增：其他副本读缓存时以 revision 判断是否失效。
        versions.bumpLiveRevision(ingestId);
        snapshotCache = null;
    }

    /** 某日全市场估值横截面；无数据时回退到之前最近一份，并带出实际日期。 */
    public Optional<ValuationSnapshotPort.Snapshot> snapshot(LocalDate dateOrNull) {
        var requested = dateOrNull != null ? dateOrNull : MarketTime.today();
        var id = active(CloudDatasets.VALUATION);
        if (id.isEmpty()) return Optional.empty();
        long revision = versions.liveRevision(id.get());
        var hit = snapshotCache;
        if (hit != null && hit.ingestId() == id.get() && hit.revision() == revision
                && hit.requested().equals(requested)) {
            return Optional.of(hit.snapshot());
        }
        var used = db.query("SELECT MAX(as_of) AS d FROM cloud_valuation "
                + "WHERE ingest_id = ? AND as_of <= ?", id.get(), requested)
            .one(Row.class).map(r -> r.asLocalDate("d")).orElse(null);
        if (used == null) return Optional.empty();

        var byCode = new HashMap<String, ValuationRecord>();
        for (Row row : db.query("SELECT code, payload FROM cloud_valuation "
                + "WHERE ingest_id = ? AND as_of = ?", id.get(), used).list(Row.class)) {
            try {
                JsonObject obj = JsonUtils.parseObject(row.asString("payload"));
                if (obj == null) continue;
                var rec = new ValuationRecord(used,
                    obj.getBigDecimal("peTtm"), obj.getBigDecimal("pbMrq"),
                    obj.getBigDecimal("psTtm"), obj.getBigDecimal("pcfOcfTtm"),
                    obj.getBigDecimal("totalMcap"));
                if (rec.peTtm() != null || rec.pbMrq() != null
                    || rec.psTtm() != null || rec.totalMcap() != null) {
                    byCode.put(row.asString("code"), rec);
                }
            } catch (RuntimeException ignored) {
                // 单条 payload 损坏不影响横截面。
            }
        }
        if (byCode.isEmpty()) return Optional.empty();
        var snapshot = new ValuationSnapshotPort.Snapshot(used, Map.copyOf(byCode));
        snapshotCache = new SnapshotCache(requested, id.get(), revision, snapshot);
        return Optional.of(snapshot);
    }

    /** 某日全市场总市值（元）；与估值横截面同源。 */
    public Optional<MarketCapPort.Caps> marketCaps(LocalDate dateOrNull) {
        return snapshot(dateOrNull).flatMap(snapshot -> {
            var caps = new HashMap<String, Double>();
            snapshot.byCode().forEach((code, rec) -> {
                if (rec.totalMcap() != null && rec.totalMcap().signum() > 0) {
                    caps.put(code, rec.totalMcap().doubleValue());
                }
            });
            return caps.isEmpty() ? Optional.empty()
                : Optional.of(new MarketCapPort.Caps(snapshot.date(), Map.copyOf(caps)));
        });
    }

    @Override
    public List<ValuationRecord> query(String code, LocalDate asOf) {
        var id = active(CloudDatasets.VALUATION);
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
