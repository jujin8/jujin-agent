package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.TradingCalendar;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.agent.storage.port.KlineMaintenancePort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** cloud 共享 K 线读端口；bars / adj_factor 都按 active ingest 读取。 */
public final class PostgresKlineStore implements KlineReadPort, KlineMaintenancePort {

    private static final String BARS = "quote.bars";
    private static final String ADJ = "quote.adj_factor";

    private record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                       BigDecimal close, long volume, BigDecimal amount) implements KLineBar {}

    private final Database db;
    private final CloudDataVersionStore versions;
    private final AdjFactorPointCache factors;

    @Inject
    public PostgresKlineStore(CloudDatabase database, CloudDataVersionStore versions,
                              AdjFactorPointCache factors) {
        this.db = database.db();
        this.versions = versions;
        this.factors = factors;
    }

    @Override
    public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                LocalDate from, LocalDate to) {
        return queryInternal(code, market, period, from, to, false, false);
    }

    @Override
    public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                   LocalDate from, LocalDate to) {
        return queryInternal(code, market, period, from, to, false, true);
    }

    @Override
    public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                     LocalDate from, LocalDate to) {
        return queryInternal(code, market, period, from, to, true, false);
    }

    private List<KLineBar> queryInternal(String code, Market market, KlinePeriod period,
                                         LocalDate from, LocalDate to, boolean index, boolean raw) {
        var ingest = active(BARS);
        if (ingest.isEmpty()) return List.of();
        var sql = new StringBuilder("SELECT d, o, h, l, c, v, amt FROM cloud_bars "
            + "WHERE code = ? AND market = ? AND period = ? AND is_index = ? AND ingest_id = ?");
        var args = new ArrayList<Object>();
        args.add(code);
        args.add(market.name());
        args.add(period.code());
        args.add(index ? 1 : 0);
        args.add(ingest.get());
        if (from != null) { sql.append(" AND d >= ?"); args.add(from); }
        if (to != null) { sql.append(" AND d <= ?"); args.add(to); }
        sql.append(" ORDER BY d");
        var bars = new ArrayList<KLineBar>();
        for (Row r : db.query(sql.toString(), args.toArray()).list(Row.class)) {
            bars.add(new Bar(r.asLocalDate("d"), r.asBigDecimal("o"), r.asBigDecimal("h"),
                r.asBigDecimal("l"), r.asBigDecimal("c"), r.asLong("v"), r.asBigDecimal("amt")));
        }
        if (!raw && !index && market == Market.CN) return adjust(code, market, bars);
        return List.copyOf(bars);
    }

    private List<KLineBar> adjust(String code, Market market, List<KLineBar> raw) {
        var points = factorPoints(code, market);
        if (points.isEmpty() || raw.isEmpty()) return raw;
        // 因子文件可能包含“已公告但尚未到除权日”的未来点；归一化基准必须取
        // 最新一根 bar 当日有效的因子，不能直接拿序列最后一点，否则会把未来
        // 除权提前折算到当前价格（实测 37 只股票最多偏差 3.1%）。
        var lastDate = raw.getFirst().date();
        for (var b : raw) if (b.date().isAfter(lastDate)) lastDate = b.date();
        double latest = factorAt(points, lastDate);
        if (latest <= 0) latest = points.get(points.size() - 1).factor();
        if (latest <= 0) return raw;
        var out = new ArrayList<KLineBar>(raw.size());
        for (var b : raw) {
            double factor = factorAt(points, b.date());
            if (factor <= 0) { out.add(b); continue; }
            double scale = factor / latest;
            var k = BigDecimal.valueOf(scale);
            out.add(new Bar(b.date(), b.open().multiply(k), b.high().multiply(k),
                b.low().multiply(k), b.close().multiply(k), b.volume(), b.amount()));
        }
        return List.copyOf(out);
    }

    private List<FactorPoint> factorPoints(String code, Market market) {
        var ingest = active(ADJ);
        if (ingest.isEmpty()) return List.of();
        long revision = versions.liveRevision(ingest.get());
        return factors.get(ingest.get(), revision, code, market,
            () -> loadFactorPoints(code, market, ingest.get()));
    }

    private List<FactorPoint> loadFactorPoints(String code, Market market, long ingestId) {
        return db.query("SELECT d, factor FROM cloud_adj_factor WHERE code = ? AND market = ? "
                + "AND ingest_id = ? ORDER BY d", code, market.name(), ingestId)
            .list(Row.class).stream()
            .map(r -> new FactorPoint(r.asLocalDate("d"), r.asBigDecimal("factor").doubleValue()))
            .toList();
    }

    private static double factorAt(List<FactorPoint> points, LocalDate date) {
        int lo = 0, hi = points.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (!points.get(mid).date().isAfter(date)) { ans = mid; lo = mid + 1; }
            else hi = mid - 1;
        }
        return ans < 0 ? 1.0 : points.get(ans).factor();
    }

    @Override
    public Optional<LocalDate> latestDate(String code, Market market, KlinePeriod period) {
        return date("MAX", code, market, period, false);
    }

    @Override
    public Optional<LocalDate> earliestDate(String code, Market market, KlinePeriod period) {
        return date("MIN", code, market, period, false);
    }

    private Optional<LocalDate> date(String agg, String code, Market market,
                                     KlinePeriod period, boolean index) {
        var ingest = active(BARS);
        if (ingest.isEmpty()) return Optional.empty();
        return db.query("SELECT " + agg + "(d) AS d FROM cloud_bars WHERE code = ? AND market = ? "
                + "AND period = ? AND is_index = ? AND ingest_id = ?",
                code, market.name(), period.code(), index ? 1 : 0, ingest.get())
            .one(Row.class).map(r -> r.asLocalDate("d"));
    }

    @Override
    public int recordCount(String code, Market market, KlinePeriod period) {
        return Math.toIntExact(count(code, market, period));
    }

    @Override
    public long count(String code, Market market, KlinePeriod period) {
        return count(code, market, period, false);
    }

    @Override
    public long countIndex(String code, Market market, KlinePeriod period) {
        return count(code, market, period, true);
    }

    private long count(String code, Market market, KlinePeriod period, boolean index) {
        var ingest = active(BARS);
        if (ingest.isEmpty()) return 0;
        return db.query("SELECT COUNT(*) AS n FROM cloud_bars WHERE code = ? AND market = ? "
                + "AND period = ? AND is_index = ? AND ingest_id = ?",
                code, market.name(), period.code(), index ? 1 : 0, ingest.get())
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
    }

    @Override
    public List<LocalDate> detectGaps(String code, Market market, KlinePeriod period,
                                      int toleranceDays) {
        var ingest = active(BARS);
        if (ingest.isEmpty()) return List.of();
        var present = new HashSet<LocalDate>();
        for (Row row : db.query("SELECT d FROM cloud_bars WHERE code = ? AND market = ? "
                + "AND period = ? AND is_index = 0 AND ingest_id = ? ORDER BY d",
                code, market.name(), period.code(), ingest.get()).list(Row.class)) {
            present.add(row.asLocalDate("d"));
        }
        if (present.size() < 2) return List.of();
        var dates = new ArrayList<>(present);
        dates.sort(LocalDate::compareTo);
        var out = new ArrayList<LocalDate>();
        for (int i = 1; i < dates.size(); i++) {
            var prev = dates.get(i - 1);
            var cur = dates.get(i);
            int missing = 0;
            for (var d = prev.plusDays(1); d.isBefore(cur); d = d.plusDays(1)) {
                if (TradingCalendar.isTradingDay(d, market)) missing++;
            }
            if (missing > toleranceDays) {
                for (var d = prev.plusDays(1); d.isBefore(cur); d = d.plusDays(1)) {
                    if (TradingCalendar.isTradingDay(d, market)) out.add(d);
                }
            }
        }
        return List.copyOf(out);
    }

    private Optional<Long> active(String dataset) {
        return versions.active(dataset).map(CloudDataVersionStore.Active::ingestId);
    }
}
