package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.agent.storage.port.FundamentalPort;

/**
 * 估值打分 — 把"便宜度"做成 0-100 的独立打分轴，供价值/GARP 选股共用。
 *
 * <h3>核心信号（均可由本地缓存 point-in-time 计算，无额外网络依赖）</h3>
 * <pre>
 *   TTM PE 便宜度 : price / TTM EPS        PE≤10→100, PE≥35→0
 *   52周价位居中   : (price-low)/(high-low) 越接近52周低点分越高
 *   PB 便宜度      : price / BPS            PB≤1→100, PB≥4→0   (数据源就绪自动纳入)
 *   股息率         : 股息率/5%              ≥5%→100            (数据源就绪自动纳入)
 * </pre>
 *
 * <p>各因子缺省(null/非法)时自动跳过，最终取可用因子的均值；
 * 完全无数据时返回中性 50（与 tech/fund/sent/flow 的基准一致），不惩罚。
 *
 * <p>本工具只依赖本地缓存、用 TTM EPS 做口径正确的 PE，且作为统一轴被价值与 GARP 共用，
 * 而不是仅作为 GARP 的近似 ±微调。
 */
public final class ValuationScoreUtil {

    private ValuationScoreUtil() {}

    // ── 估值锚点（A股价值区间经验值，可按需调参）──
    private static final double PE_CHEAP = 10, PE_EXPENSIVE = 35;
    private static final double PB_CHEAP = 1.0, PB_EXPENSIVE = 4.0;
    private static final double DIV_YIELD_REF = 5.0; // 股息率≥5% → 满分

    /**
     * 估值综合分 (0-100, 基准 50)。
     * 各因子缺省(null/非法)时自动跳过，最终取可用因子的均值。
     */
    public static double score(Double peTtm, Double pb, Double priceRank52w, Double dividendYield) {
        var parts = new ArrayList<Double>();

        if (peTtm != null && peTtm > 0) {
            parts.add(scale(peTtm, PE_CHEAP, PE_EXPENSIVE));
        }
        if (pb != null && pb > 0) {
            parts.add(scale(pb, PB_CHEAP, PB_EXPENSIVE));
        }
        if (priceRank52w != null && priceRank52w >= 0 && priceRank52w <= 1) {
            parts.add((1 - priceRank52w) * 100);
        }
        if (dividendYield != null && dividendYield > 0) {
            parts.add(FactorMath.clamp(dividendYield / DIV_YIELD_REF * 100));
        }

        if (parts.isEmpty()) return 50;
        double sum = 0;
        for (double p : parts) sum += p;
        return FactorMath.clamp(sum / parts.size());
    }

    /** 把某指标按 [cheap, expensive] 线性映射为 100→0 的便宜度分。 */
    private static double scale(double v, double cheap, double expensive) {
        double t = (expensive - v) / (expensive - cheap);
        return FactorMath.clamp(t * 100);
    }




    // ═══════════════════════════════════════════════════
    // 由本地数据解析估值输入（point-in-time）
    // ═══════════════════════════════════════════════════





    /**
     * 由预解析的 (reportDate → eps&gt;0) 行算 TTM EPS（无 JSON 解析，供预计算批量场景复用）。
     * 算法与 {@link #ttmEpsFromCacheLines} 完全一致。
     */
    public static Double ttmEpsFromEpsRows(Map<LocalDate, Double> unique) {
        if (unique == null || unique.isEmpty()) return null;

        var rows = new ArrayList<>(unique.entrySet());
        rows.sort(Map.Entry.comparingByKey());
        var latest = rows.get(rows.size() - 1);
        LocalDate latestDate = latest.getKey();
        double latestEps = latest.getValue();
        int month = latestDate.getMonthValue();
        int day = latestDate.getDayOfMonth();

        // 年报即全年累计，直接是 TTM。
        if (month == 12 && day == 31) return round2(latestEps);

        // 季度累计口径：TTM = 上一年年报 - 上一年同期累计 + 本期累计。
        Map.Entry<LocalDate, Double> latestAnnual = null;
        for (int i = rows.size() - 1; i >= 0; i--) {
            var r = rows.get(i);
            if (r.getKey().getMonthValue() == 12 && r.getKey().getDayOfMonth() == 31
                    && !r.getKey().isAfter(latestDate)) {
                latestAnnual = r;
                break;
            }
        }
        if (latestAnnual != null && (month == 3 || month == 6 || month == 9)) {
            LocalDate prevSame = LocalDate.of(latestDate.getYear() - 1, month, day);
            Double prevYearSame = unique.get(prevSame);
            if (prevYearSame != null) {
                return round2(latestAnnual.getValue() - prevYearSame + latestEps);
            }
        }
        // 缺少可比同期数据时退回最新年报（若有），否则用最新累计值，绝不用旧 Q1 硬推。
        if (latestAnnual != null) return round2(latestAnnual.getValue());
        return round2(latestEps);
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
