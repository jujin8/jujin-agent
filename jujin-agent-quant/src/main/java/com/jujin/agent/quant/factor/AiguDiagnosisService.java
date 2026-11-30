package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.List;

/**
 * 单股艾古诊断入口（Phase 1）—— 只读、按需、不写任何面板。
 *
 * <p>它不参与现有 {@code AiguStrategy} 的买卖判定；只是把
 * {@link AiguAnalyzer} 接到真实 K 线读取端口，供诊断 API/工具使用。
 * 价格口径固定为前复权（{@link KlineReadPort#query}）；获利盘/供给是成交量
 * 衰减近似，不冒充真实筹码分布。
 */
public final class AiguDiagnosisService {

    private final KlineReadPort klines;

    @Inject
    public AiguDiagnosisService(KlineReadPort klines) {
        this.klines = klines;
    }

    public AiguAssessment diagnose(String code, LocalDate asOf) {
        if (code == null || code.isBlank() || asOf == null) {
            return AiguAssessment.empty(0, "缺少股票代码或诊断日期");
        }
        List<KLineBar> bars = klines.query(code, Market.CN, KlinePeriod.DAILY,
            asOf.minusDays(500), asOf);
        if (bars == null || bars.isEmpty()) {
            return AiguAssessment.empty(0, "本地没有 " + code + " 截至 " + asOf + " 的 K 线");
        }
        int listedDays = -1;
        var earliest = klines.earliestDate(code, Market.CN, KlinePeriod.DAILY);
        if (earliest.isPresent() && !earliest.get().isAfter(asOf)) {
            listedDays = TradingCalendar.tradingDaysBetween(earliest.get(), asOf);
        }
        return AiguAnalyzer.analyze(bars, listedDays);
    }
}
