package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SnapshotMatrix;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** cloud 共享每日快照/市场上下文；预计算写入，回测/评分读取。 */
public final class PostgresMarketSnapshotStore implements MarketSnapshotPort {

    private final Database db;

    @Inject
    public PostgresMarketSnapshotStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public Optional<Map<String, SnapshotRow>> getDailyChunk(LocalDate asOf) {
        var rows = rows(asOf);
        if (rows.isEmpty()) return Optional.empty();
        var out = new LinkedHashMap<String, SnapshotRow>();
        for (var row : rows) out.put(row.code(), row);
        return Optional.of(out);
    }

    @Override
    public Optional<SnapshotMatrix> getDailyChunkMatrix(LocalDate asOf) {
        var rows = rows(asOf);
        return rows.isEmpty() ? Optional.empty() : Optional.of(matrix(asOf, rows));
    }

    @Override
    public Map<LocalDate, SnapshotMatrix> getAllChunkMatrices(LocalDate from, LocalDate to) {
        var grouped = new LinkedHashMap<LocalDate, ArrayList<SnapshotRow>>();
        for (Row row : db.query("SELECT * FROM cloud_snapshot WHERE as_of BETWEEN ? AND ? "
                + "ORDER BY as_of, code", from, to).list(Row.class)) {
            var snapshot = toSnapshot(row);
            grouped.computeIfAbsent(snapshot.asOf(), k -> new ArrayList<>()).add(snapshot);
        }
        var out = new LinkedHashMap<LocalDate, SnapshotMatrix>();
        grouped.forEach((date, rows) -> out.put(date, matrix(date, rows)));
        return out;
    }

    @Override
    public Optional<MarketContextRow> getMarketContext(LocalDate asOf) {
        return db.query("SELECT * FROM cloud_market_context WHERE as_of = ?", asOf)
            .one(Row.class).map(PostgresMarketSnapshotStore::toContext);
    }

    @Override
    public Map<LocalDate, MarketContextRow> getAllMarketContexts(LocalDate from, LocalDate to) {
        var out = new LinkedHashMap<LocalDate, MarketContextRow>();
        for (Row row : db.query("SELECT * FROM cloud_market_context WHERE as_of BETWEEN ? AND ? "
                + "ORDER BY as_of", from, to).list(Row.class)) {
            var ctx = toContext(row);
            out.put(ctx.asOf(), ctx);
        }
        return out;
    }

    @Override
    public void upsertDailyChunk(LocalDate asOf, List<SnapshotRow> rows) {
        db.transaction(() -> {
            db.execute("DELETE FROM cloud_snapshot WHERE as_of = ?", asOf);
            for (SnapshotRow row : rows) {
                db.execute("INSERT INTO cloud_snapshot(as_of, code, is_st, tradeable, liquid, "
                        + "close_price, open_price, high_price, low_price, volume, amount) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    asOf, row.code(), row.isSt(), row.tradeable(), row.liquid(),
                    row.closePrice(), row.openPrice(), row.highPrice(), row.lowPrice(),
                    row.volume(), row.amount());
            }
        });
    }

    @Override
    public void upsertMarketContext(MarketContextRow ctx) {
        db.execute("INSERT INTO cloud_market_context(as_of, timing_score, drawdown_60d, "
                + "trend_regime, benchmark_change, sector_heat) VALUES (?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (as_of) DO UPDATE SET timing_score = EXCLUDED.timing_score, "
                + "drawdown_60d = EXCLUDED.drawdown_60d, trend_regime = EXCLUDED.trend_regime, "
                + "benchmark_change = EXCLUDED.benchmark_change, "
                + "sector_heat = EXCLUDED.sector_heat",
            ctx.asOf(), ctx.timingScore(), ctx.drawdown60d(), ctx.trendRegime(),
            ctx.benchmarkChange(), JsonUtils.toJson(ctx.sectorHeat() == null ? Map.of() : ctx.sectorHeat()));
    }

    @Override
    public void upsertMarketContextBatch(List<MarketContextRow> rows) {
        if (rows == null || rows.isEmpty()) return;
        db.transaction(() -> rows.forEach(this::upsertMarketContext));
    }

    private List<SnapshotRow> rows(LocalDate asOf) {
        var out = new ArrayList<SnapshotRow>();
        for (Row row : db.query("SELECT * FROM cloud_snapshot WHERE as_of = ? ORDER BY code", asOf)
                .list(Row.class)) {
            out.add(toSnapshot(row));
        }
        return out;
    }

    private static SnapshotMatrix matrix(LocalDate date, List<SnapshotRow> rows) {
        rows.sort(Comparator.comparing(SnapshotRow::code));
        int n = rows.size();
        var codes = new String[n];
        var flags = new byte[n];
        var close = new double[n];
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var volume = new long[n];
        var amount = new double[n];
        for (int i = 0; i < n; i++) {
            var r = rows.get(i);
            codes[i] = r.code();
            flags[i] = (byte) ((r.isSt() ? 1 : 0) | (r.tradeable() ? 2 : 0) | (r.liquid() ? 4 : 0));
            close[i] = r.closePrice(); open[i] = r.openPrice();
            high[i] = r.highPrice(); low[i] = r.lowPrice();
            volume[i] = r.volume(); amount[i] = r.amount();
        }
        return new SnapshotMatrix(date, codes, flags, close, open, high, low, volume, amount);
    }

    private static SnapshotRow toSnapshot(Row row) {
        return new SnapshotRow(row.asString("code"), row.asLocalDate("as_of"),
            Boolean.TRUE.equals(row.asBoolean("is_st")),
            Boolean.TRUE.equals(row.asBoolean("tradeable")),
            Boolean.TRUE.equals(row.asBoolean("liquid")),
            row.asBigDecimal("close_price").doubleValue(),
            row.asBigDecimal("open_price").doubleValue(),
            row.asBigDecimal("high_price").doubleValue(),
            row.asBigDecimal("low_price").doubleValue(),
            row.asLong("volume"), row.asBigDecimal("amount").doubleValue());
    }

    private static MarketContextRow toContext(Row row) {
        Map<String, Double> heat = Map.of();
        String raw = row.asString("sector_heat");
        if (raw != null && !raw.isBlank()) {
            JsonObject object = JsonUtils.parseObject(raw);
            if (object != null) {
                var tmp = new LinkedHashMap<String, Double>();
                object.toMap().forEach((k, v) -> {
                    if (v instanceof Number n) tmp.put(k, n.doubleValue());
                });
                heat = Map.copyOf(tmp);
            }
        }
        return new MarketContextRow(row.asLocalDate("as_of"),
            row.asBigDecimal("timing_score").doubleValue(),
            row.asBigDecimal("drawdown_60d").doubleValue(),
            row.asInt("trend_regime"),
            row.asBigDecimal("benchmark_change").doubleValue(), heat);
    }
}
