package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.market.normalize.MarketBarIngestor;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/**
 * 周/月 K 线重建 —— **只读本地 raw 日线派生，不再单独请求数据源**。
 *
 * <p>方案 A 下 K 线存储真实价，读取时统一按复权因子转前复权；因此派生必须用
 * {@link KlineStore#queryRaw}，否则会把已复权的日线再聚合一次，形成双重缩放。
 *
 * <p>起点向前多留一个月：窗口边界可能落在周/月中间，重叠区让跨边界的周/月被完整重算，
 * upsert 按日期幂等合并。
 */
public final class PeriodRebuildService {

    private final KlineReadPort klineStore;
    private final MarketBarIngestor ingestor;

    public PeriodRebuildService(KlineStore klineStore, MarketBarIngestor ingestor) {
        this((KlineReadPort) klineStore, ingestor);
    }

    @Inject
    public PeriodRebuildService(KlineReadPort klineStore, MarketBarIngestor ingestor) {
        this.klineStore = klineStore;
        this.ingestor = ingestor;
    }

    /**
     * 重建一只票的周/月线。
     *
     * @return 写入/合并的周期数（0 = 无数据或不足，按正常 no-op 处理）
     */
    public int rebuildOne(String code, LocalDate from, LocalDate to) {
        if (code == null || code.isBlank() || from == null) return 0;
        LocalDate end = to == null ? MarketTime.today() : to;
        LocalDate start = from.minusMonths(1);
        var daily = klineStore.queryRaw(code, Market.CN, KlinePeriod.DAILY, start, end);
        if (daily == null || daily.size() < 20) return 0;

        int written = 0;
        var weekly = TechnicalSummary.computeWeekly(daily);
        if (weekly != null && weekly.bars() != null && !weekly.bars().isEmpty()) {
            ingestor.ingestDerived("period-rebuild", code, Market.CN, KlinePeriod.WEEKLY,
                weekly.bars(), java.time.Instant.now(), null);
            written += weekly.bars().size();
        }
        var monthly = TechnicalSummary.computeMonthly(daily);
        if (monthly != null && monthly.bars() != null && !monthly.bars().isEmpty()) {
            ingestor.ingestDerived("period-rebuild", code, Market.CN, KlinePeriod.MONTHLY,
                monthly.bars(), java.time.Instant.now(), null);
            written += monthly.bars().size();
        }
        return written;
    }
}
