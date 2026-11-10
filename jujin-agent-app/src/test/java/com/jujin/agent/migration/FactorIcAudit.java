package com.jujin.agent.migration;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.data.model.KlinePeriod;

/**
 * 单因子有效性审计 — 逐因子分层收益（top decile 未来20日收益 − bottom decile）。
 *
 * <p>对 2025-01 起每 20 个交易日取一个横截面，截面内按因子值分组：
 * top 10% 股票未来 20 交易日平均收益 vs bottom 10% → 分层收益差（>0 因子有效）。
 * 输出各因子均值 IC 基线表，为权重配置提供实证依据。
 */
public final class FactorIcAudit {

    private static final Logger LOG = LoggerFactory.getLogger(FactorIcAudit.class);

    private static final LocalDate FROM = LocalDate.of(2025, 1, 1);
    private static final int CROSS_SECTION_STEP = 20;   // 每20个交易日一个截面
    private static final int FORWARD_DAYS = 20;         // 未来持有期(交易日)
    private static final int LOOKAHEAD_CAL = FORWARD_DAYS * 2 + 10;

    /** 待审计因子（动量系/情绪资金系/艾古系）。 */
    private static final List<String> FACTORS = List.of(
        "MOMENTUM", "REL_MOMENTUM", "PRICE52W", "MOMENTUM_ACCEL",
        "RSI", "MACD_DIF", "SECTOR_HEAT", "SENTIMENT", "FLOW", "VOLUME",
        "MOMENTUM_LEADERSHIP", "LIMIT_UP_HEAT", "ROADMAP", "REVERSAL",
        "ACCUMULATION", "CONSOL_ZONE", "EPS_GROWTH");

    private FactorIcAudit() {}

    public static void main(String[] args) throws Exception {
        Path homeDir = Path.of(args.length > 0 ? args[0] : System.getProperty("user.home") + "/.jujin-agent");
        var klineStore = new KlineStore(homeDir);

        // 三库→两库合并后预计算表并入 store/fundamentals（修复：旧路径操作过期数据/直接失败）
        String url = "jdbc:h2:file:" + homeDir.resolve(com.jujin.agent.data.StoragePaths.STORE_FUNDAMENTALS)
            + ";AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0";
        try (var conn = DriverManager.getConnection(url, "sa", "")) {
            // 1. 交易日序列
            var days = new ArrayList<LocalDate>();
            try (var rs = conn.createStatement().executeQuery(
                    "SELECT DISTINCT as_of FROM precomputed_factors WHERE as_of >= '" + FROM + "' ORDER BY as_of")) {
                while (rs.next()) days.add(rs.getDate(1).toLocalDate());
            }
            var sections = new ArrayList<LocalDate>();
            for (int i = 0; i < days.size(); i += CROSS_SECTION_STEP) sections.add(days.get(i));
            LOG.info("截面 {} 个交易日, 取 {} 个横截面", days.size(), sections.size());

            // 2. 逐截面: 因子值 + 未来20日收益 → 分层差
            Map<String, List<Double>> layerSpreads = new LinkedHashMap<>();
            for (var f : FACTORS) layerSpreads.put(f, new ArrayList<>());
            int done = 0;

            for (var d : sections) {
                var factorValues = new HashMap<String, Map<String, Double>>();
                var codes = new ArrayList<String>();
                try (var ps = conn.prepareStatement(
                        "SELECT code, factors_json FROM precomputed_factors WHERE as_of = ?")) {
                    ps.setDate(1, java.sql.Date.valueOf(d));
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String code = rs.getString(1);
                            JsonObject obj;
                            try {
                                obj = JsonUtils.parseObject(rs.getString(2));
                            } catch (Exception e) {
                                continue;
                            }
                            if (obj == null) continue;
                            codes.add(code);
                            for (var f : FACTORS) {
                                Double v = obj.getDouble(f);
                                if (v != null && v > 0) {
                                    factorValues.computeIfAbsent(f, k -> new HashMap<>()).put(code, v);
                                }
                            }
                        }
                    }
                }
                if (codes.isEmpty()) continue;

                // 未来20交易日收益（K线）
                var fwdReturn = new HashMap<String, Double>();
                for (String code : codes) {
                    try {
                        var bars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
                            d, d.plusDays(LOOKAHEAD_CAL));
                        if (bars.size() < FORWARD_DAYS + 1) continue;
                        double p0 = bars.get(0).close().doubleValue();
                        double p1 = bars.get(FORWARD_DAYS).close().doubleValue();
                        if (p0 > 0) fwdReturn.put(code, p1 / p0 - 1);
                    } catch (Exception ignored) {}
                }
                if (fwdReturn.size() < 100) continue;

                for (var f : FACTORS) {
                    var values = factorValues.get(f);
                    if (values == null || values.size() < 200) continue;
                    var ranked = new ArrayList<Map.Entry<String, Double>>(values.entrySet());
                    ranked.sort(Map.Entry.comparingByValue());
                    int n = ranked.size();
                    int decile = Math.max(1, n / 10);
                    double top = 0, bottom = 0;
                    int tc = 0, bc = 0;
                    for (int i = n - decile; i < n; i++) {
                        Double r = fwdReturn.get(ranked.get(i).getKey());
                        if (r != null) { top += r; tc++; }
                    }
                    for (int i = 0; i < decile; i++) {
                        Double r = fwdReturn.get(ranked.get(i).getKey());
                        if (r != null) { bottom += r; bc++; }
                    }
                    if (tc > 0 && bc > 0) {
                        layerSpreads.get(f).add(top / tc - bottom / bc);
                    }
                }
                done++;
            }

            // 3. 汇总
            System.out.println("\n=== 单因子分层收益审计 (2025-01 ~ 2026-08, " + done + " 个截面) ===");
            System.out.printf("%-22s %10s %10s %10s %10s%n", "因子", "截面数", "均值IC", "正率", "标准差");
            var sorted = new ArrayList<Map.Entry<String, List<Double>>>(layerSpreads.entrySet());
            sorted.sort((a, b) -> Double.compare(mean(b.getValue()), mean(a.getValue())));
            for (var e : sorted) {
                var vals = e.getValue();
                if (vals.isEmpty()) continue;
                double m = mean(vals);
                long pos = vals.stream().filter(v -> v > 0).count();
                double sd = std(vals, m);
                System.out.printf("%-22s %10d %10.4f %9.0f%% %10.4f%n",
                    e.getKey(), vals.size(), m, pos * 100.0 / vals.size(), sd);
            }
        }
    }

    private static double mean(List<Double> v) {
        return v.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static double std(List<Double> v, double mean) {
        if (v.size() < 2) return 0;
        double s = v.stream().mapToDouble(x -> (x - mean) * (x - mean)).sum();
        return Math.sqrt(s / (v.size() - 1));
    }
}
