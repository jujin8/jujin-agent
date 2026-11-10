package com.jujin.agent.quant.contract;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;
import java.util.Map;

/**
 * 某一交易日的市场全貌 — 策略信号层的唯一数据输入。
 * <p>价格延迟加载：先在预加载的 prices map 中找，再到 fallback 中找。
 */
public record MarketSnapshot(
    LocalDate             date,
    Market                market,
    Map<String, Double>   prices,             // code → 收盘价 (预加载池)
    Map<String, Double>   sectorHeat,         // 板块名 → 热度系数
    Map<String, Boolean>  suspensions,        // code → 是否停牌
    double                benchmarkChange,    // 基准当日涨跌幅
    double                benchmarkVolatility20d, // 基准20日波动率
    double                timingScore,        // 市场择时分 [0,100]
    double                benchmarkDrawdown60d, // 基准60日回撤深度 (用于 CONTRARIAN)
    int                   trendRegime,       // 2=BULL(价>200MA+60MA↑) 1=CHOP 0=BEAR
    double                medianChg20,       // 市场宽度: 全市场中位个股20日涨幅(整体强弱)
    MarketDataAccess      fallback           // 延迟加载fallback（null则无）
) {
    // 确保外部传入的 map 不被意外修改，同时保留内部延迟加载能力
    public MarketSnapshot {
        prices = new java.util.HashMap<>(prices != null ? prices : Map.of());           // mutable: price() 延迟加载用
        sectorHeat = Map.copyOf(sectorHeat != null ? sectorHeat : Map.of());            // immutable: 只读
        suspensions = Map.copyOf(suspensions != null ? suspensions : Map.of());         // immutable: 只读
    }



    /** 获取价格：优先预加载池，miss 时从 fallback 延迟加载。 */
    public double price(String code) {
        var v = prices.get(code);
        if (v != null) return v;
        if (fallback != null) {
            var p = fallback.closingPrice(code, market, date);
            if (p.isPresent()) {
                prices.put(code, p.getAsDouble());
                return p.getAsDouble();
            }
        }
        return 0.0;
    }

    public boolean isSuspended(String code) {
        return suspensions.getOrDefault(code, false);
    }
}
