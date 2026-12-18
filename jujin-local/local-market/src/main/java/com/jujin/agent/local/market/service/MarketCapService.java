package com.jujin.agent.local.market.service;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.local.storage.db.PayloadStore;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 全市场总市值 —— 从估值表的 {@code totalMcap} 字段一次读出当天全市场。
 *
 * <p>估值表按 (code, as_of) 存 JSON payload，逐股查会发 5000 次查询；这里改成
 * 一次 `WHERE as_of = ?` 全量读取，解析后缓存最近一次结果。
 *
 * <p><b>覆盖</b>：本地估值数据从 2026-03-20 起。更早的日期拿不到市值，
 * 调用方应回退等权并在输出里注明，不能把缺失市值当成 0 权重。
 */
public final class MarketCapService implements MarketCapPort {

    private final PayloadStore store;

    private volatile Cached cached;

    private record Cached(LocalDate requested, long version, Caps caps) {}

    @Inject
    public MarketCapService(PayloadStore store) {
        this.store = store;
    }

    @Override
    public Optional<Caps> marketCaps(LocalDate dateOrNull) {
        LocalDate requested = dateOrNull != null ? dateOrNull : MarketTime.today();
        long version = store.writeVersion();
        var hit = cached;
        if (hit != null && hit.requested().equals(requested) && hit.version() == version) {
            return Optional.of(hit.caps());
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

        var byCode = new HashMap<String, Double>(rows.size() * 2);
        for (var e : rows.entrySet()) {
            try {
                var obj = JsonUtils.parseObject(e.getValue());
                if (obj == null) continue;
                BigDecimal mcap = obj.getBigDecimal("totalMcap");
                if (mcap != null && mcap.doubleValue() > 0) {
                    byCode.put(e.getKey(), mcap.doubleValue());
                }
            } catch (RuntimeException ignored) {
                // 单条 payload 损坏不影响其它股票；覆盖率会在输出里体现。
            }
        }
        if (byCode.isEmpty()) return Optional.empty();
        var caps = new Caps(used, Map.copyOf(byCode));
        cached = new Cached(requested, store.writeVersion(), caps);
        return Optional.of(caps);
    }
}
