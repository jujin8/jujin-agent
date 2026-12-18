package com.jujin.agent.local.market.service;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.local.storage.db.PayloadStore;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 全市场估值快照 —— 一次读出某日所有股票的 PE/PB/PS/PCF/总市值。
 *
 * <p>数据来自估值表 `valuation` 的 payload；请求日无数据时回退到之前最近一份，
 * 并如实返回实际日期。逐股历史仍走 {@code ValuationPort}。
 */
public final class ValuationSnapshotService implements ValuationSnapshotPort {

    private final PayloadStore store;

    private volatile Cached cached;

    private record Cached(LocalDate requested, long version, Snapshot snapshot) {}

    @Inject
    public ValuationSnapshotService(PayloadStore store) {
        this.store = store;
    }

    @Override
    public Optional<Snapshot> valuation(LocalDate dateOrNull) {
        LocalDate requested = dateOrNull != null ? dateOrNull : MarketTime.today();
        long version = store.writeVersion();
        var hit = cached;
        if (hit != null && hit.requested().equals(requested) && hit.version() == version) {
            return Optional.of(hit.snapshot());
        }

        Map<String, String> rows = store.payloadsAt("valuation", requested);
        LocalDate used = requested;
        if (rows.isEmpty()) {
            var latest = store.latestAsOfOnOrBefore("valuation", requested);
            if (latest.isEmpty()) return Optional.empty();
            used = latest.get();
            if (!used.equals(requested)) rows = store.payloadsAt("valuation", used);
        }
        if (rows.isEmpty()) return Optional.empty();

        var byCode = new HashMap<String, ValuationRecord>(rows.size() * 2);
        for (var e : rows.entrySet()) {
            try {
                JsonObject obj = JsonUtils.parseObject(e.getValue());
                if (obj == null) continue;
                LocalDate d = used;
                String ds = obj.getString("date");
                if (ds != null) {
                    try { d = LocalDate.parse(ds); } catch (RuntimeException ignored) { /* keep used */ }
                }
                var rec = new ValuationRecord(d,
                    obj.getBigDecimal("peTtm"), obj.getBigDecimal("pbMrq"),
                    obj.getBigDecimal("psTtm"), obj.getBigDecimal("pcfOcfTtm"),
                    obj.getBigDecimal("totalMcap"));
                if (rec.peTtm() != null || rec.pbMrq() != null
                    || rec.psTtm() != null || rec.totalMcap() != null) {
                    byCode.put(e.getKey(), rec);
                }
            } catch (RuntimeException ignored) {
                // 单条 payload 损坏不影响其它股票；覆盖率会在输出里体现。
            }
        }
        if (byCode.isEmpty()) return Optional.empty();
        var snapshot = new Snapshot(used, Map.copyOf(byCode));
        cached = new Cached(requested, store.writeVersion(), snapshot);
        return Optional.of(snapshot);
    }
}
