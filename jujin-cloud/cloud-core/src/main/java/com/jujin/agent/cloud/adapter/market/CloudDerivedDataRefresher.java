package com.jujin.agent.cloud.adapter.market;

import com.jujin.agent.cloud.store.market.CloudDatasets;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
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
public final class CloudDerivedDataRefresher implements CloudDerivedDataRefresherPort, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CloudDerivedDataRefresher.class);
    private static final long DEBOUNCE_MS = 1500;

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;
    private final com.jujin.agent.market.derive.SectorDerivePort sectors;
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
    private int consecutiveFailures;

    @Inject
    public CloudDerivedDataRefresher(CloudDatabase database, CloudDataVersionStore versions,
                                     MarketSnapshotPort snapshots, com.jujin.agent.market.derive.SectorDerivePort sectors,
                                     MarketContextRebuilder context) {
        this.database = database;
        this.versions = versions;
        this.sectors = sectors;
        this.context = context;
    }

    /** 合并待处理日期区间，短延迟后异步重建；调用方无需等待。 */
    public synchronized void schedule(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return;
        pendingFrom = pendingFrom == null || from.isBefore(pendingFrom) ? from : pendingFrom;
        pendingTo = pendingTo == null || to.isAfter(pendingTo) ? to : pendingTo;
        scheduleLocked(DEBOUNCE_MS);
    }

    private synchronized void scheduleLocked(long delayMs) {
        if (scheduled) return;
        scheduled = true;
        try {
            executor.schedule(() -> {
                synchronized (this) {
                    scheduled = false;
                }
                try {
                    runNow();
                } catch (RuntimeException e) {
                    LOG.warn("[cloud] 派生数据异步重建失败: {}", e.getMessage());
                }
            }, Math.max(1, delayMs), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            scheduled = false;
            LOG.warn("[cloud] 派生数据重建调度失败: {}", e.getMessage());
        }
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
        try {
            rebuild(from, to);
            synchronized (this) {
                consecutiveFailures = 0;
            }
        } catch (RuntimeException e) {
            // 失败必须保留/合并待处理区间并带退避重试，否则刷新的 bars 永远缺对应 snapshot/context。
            synchronized (this) {
                pendingFrom = pendingFrom == null || from.isBefore(pendingFrom) ? from : pendingFrom;
                pendingTo = pendingTo == null || to.isAfter(pendingTo) ? to : pendingTo;
                consecutiveFailures = Math.min(consecutiveFailures + 1, 10);
                long delay = Math.min(30 * 60 * 1000L,
                    30_000L << Math.min(consecutiveFailures - 1, 6));
                scheduleLocked(delay);
            }
            throw e;
        }
    }

    /** 运维入口：同步重建指定区间的 snapshot 和 market_context。 */
    public void rebuild(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) {
            throw new IllegalArgumentException("日期区间非法: " + from + " → " + to);
        }
        ensureDailyUniverse(from, to);
        try {
            rebuildSnapshot(from, to);
        } catch (RuntimeException e) {
            LOG.warn("[cloud] snapshot 派生重建失败 [{}, {}]: {}", from, to, e.getMessage());
            throw e;
        }
        if (sectors != null) {
            try {
                sectors.derive(from, to);
            } catch (RuntimeException e) {
                LOG.warn("[cloud] 板块派生失败 [{}, {}]: {}", from, to, e.getMessage());
            }
        }
        try {
            context.rebuild(from, to);
        } catch (RuntimeException e) {
            LOG.warn("[cloud] market_context 派生重建失败 [{}, {}]: {}", from, to, e.getMessage());
            throw e;
        }
    }

    /**
     * 给行情刷新后的新日期补 universe 行：行情刷新只写 bars，snapshot 重建需要
     * bars ∩ daily_universe；没有这一步，新交易日的 snapshot 会整日缺失。
     *
     * <p>标记口径：is_st / liquid 从该股最近一条历史 universe 继承；
     * tradeable = 非 ST 且当日有成交量。新代码没有历史时默认 is_st=0、liquid=1。
     */
    private void ensureDailyUniverse(LocalDate from, LocalDate to) {
        var bars = versions.active(CloudDatasets.BARS);
        if (bars.isEmpty()) return;
        long universe = versions.ensureLiveIngest(CloudDatasets.DAILY_UNIVERSE,
            "live:universe").ingestId();
        // 逐日插入：INSERT ... SELECT 看不到同一条语句刚插入的 universe 行，
        // 连续缺失多个交易日时 is_st/liquid 无法逐日继承。
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            database.db().execute("""
                INSERT INTO cloud_daily_universe(code, market, as_of, is_st, tradeable, liquid,
                    ingest_id)
                SELECT b.code, b.market, b.d,
                       COALESCE(u.is_st, 0),
                       CASE WHEN COALESCE(u.is_st, 0) = 1 THEN 0
                            WHEN b.v > 0 THEN 1 ELSE 0 END,
                       COALESCE(u.liquid, 1),
                       ?
                FROM cloud_bars b
                LEFT JOIN LATERAL (
                    SELECT is_st, liquid
                    FROM cloud_daily_universe u2
                    WHERE u2.code = b.code AND u2.market = b.market AND u2.as_of < b.d
                    ORDER BY u2.as_of DESC
                    LIMIT 1
                ) u ON TRUE
                WHERE b.ingest_id = ? AND b.period = 'D' AND b.is_index = 0
                  AND b.d = ?
                ON CONFLICT (code, market, as_of, ingest_id) DO NOTHING
                """, universe, bars.get().ingestId(), d);
        }
    }

    /** 停机时停止定时器（未执行区间留在 pending，下次启动刷新或运维重建可补）。 */
    @Override
    public void close() {
        executor.shutdownNow();
    }

    private void rebuildSnapshot(LocalDate from, LocalDate to) {
        var bars = versions.active(CloudDatasets.BARS);
        var universe = versions.active(CloudDatasets.DAILY_UNIVERSE);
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
