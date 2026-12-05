package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.agent.quant.precompute.MarketContextRebuilder;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 行情刷新后的派生数据重建：按被刷新日期区间重算 cloud_snapshot 和 market_context。
 * 多次刷新通过短延迟合并为一次，避免 refreshAll 每只股票都重算全表。
 */
public final class CloudDerivedDataRefresher implements CloudDerivedDataRefresherPort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudDerivedDataRefresher.class);
    private static final long DEBOUNCE_MS = 1500;

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;
    private final MarketContextRebuilder context;
    private final ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "cloud-derived-refresh");
            t.setDaemon(true);
            return t;
        });

    private LocalDate pendingFrom;
    private LocalDate pendingTo;
    private boolean scheduled;

    @Inject
    public CloudDerivedDataRefresher(CloudDatabase database, CloudDataVersionStore versions,
                                     MarketSnapshotPort snapshots,
                                     MarketContextRebuilder context) {
        this.database = database;
        this.versions = versions;
        this.context = context;
    }

    /** 合并待处理日期区间，短延迟后异步重建；调用方无需等待。 */
    public synchronized void schedule(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return;
        pendingFrom = pendingFrom == null || from.isBefore(pendingFrom) ? from : pendingFrom;
        pendingTo = pendingTo == null || to.isAfter(pendingTo) ? to : pendingTo;
        if (scheduled) return;
        scheduled = true;
        executor.schedule(() -> {
            synchronized (this) {
                scheduled = false;
            }
            runNow();
        }, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /** 同步执行当前合并区间；测试/关闭前显式 flush 用。 */
    public void runNow() {
        LocalDate from;
        LocalDate to;
        synchronized (this) {
            from = pendingFrom;
            to = pendingTo;
            pendingFrom = null;
            pendingTo = null;
        }
        if (from == null || to == null) return;
        rebuild(from, to);
    }

    /** 运维入口：同步重建指定区间的 snapshot 和 market_context。 */
    public void rebuild(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) {
            throw new IllegalArgumentException("日期区间非法: " + from + " → " + to);
        }
        try {
            rebuildSnapshot(from, to);
        } catch (RuntimeException e) {
            LOG.warn("[cloud] snapshot 派生重建失败 [{}, {}]: {}", from, to, e.getMessage());
            throw e;
        }
        try {
            context.rebuild(from, to);
        } catch (RuntimeException e) {
            LOG.warn("[cloud] market_context 派生重建失败 [{}, {}]: {}", from, to, e.getMessage());
            throw e;
        }
    }

    private void rebuildSnapshot(LocalDate from, LocalDate to) {
        var bars = versions.active(QuoteSqliteImporter.BARS);
        var universe = versions.active(QuoteSqliteImporter.DAILY_UNIVERSE);
        if (bars.isEmpty() || universe.isEmpty()) return;
        database.db().transaction(() -> {
            database.db().execute("DELETE FROM cloud_snapshot WHERE as_of BETWEEN ? AND ?",
                from, to);
            database.db().execute("""
                INSERT INTO cloud_snapshot(as_of,code,is_st,tradeable,liquid,close_price,
                    open_price,high_price,low_price,volume,amount)
                SELECT b.d,b.code,(u.is_st <> 0),(u.tradeable <> 0),(u.liquid <> 0),
                    b.c,b.o,b.h,b.l,b.v,b.amt
                FROM cloud_bars b
                JOIN cloud_daily_universe u
                  ON u.code=b.code AND u.as_of=b.d AND u.ingest_id=?
                WHERE b.ingest_id=? AND b.period='D' AND b.is_index=0
                  AND b.d BETWEEN ? AND ?
                ON CONFLICT (as_of,code) DO UPDATE SET
                    is_st=EXCLUDED.is_st,tradeable=EXCLUDED.tradeable,liquid=EXCLUDED.liquid,
                    close_price=EXCLUDED.close_price,open_price=EXCLUDED.open_price,
                    high_price=EXCLUDED.high_price,low_price=EXCLUDED.low_price,
                    volume=EXCLUDED.volume,amount=EXCLUDED.amount
                """, universe.get().ingestId(), bars.get().ingestId(), from, to);
        });
        LOG.info("[cloud] snapshot 派生重建完成 [{}, {}]", from, to);
    }
}
