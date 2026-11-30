package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 手动校准工具（默认跳过，不进 CI）：从 quote.db 读日线，扫描 R1/R4，
 * 输出事件特征 + 前向收益 CSV。
 *
 * <p>运行示例：
 * <pre>
 * mvn -o -q -pl jujin-agent-quant \
 *   -Dtest=AiguCalibrationTest -Daigu.calibrate=true \
 *   -Daigu.data=/Users/dzb/Projects/jujin-agent-data/data \
 *   -Daigu.from=2023-01-01 -Daigu.to=2024-12-31 -Daigu.every=10 \
 *   -Daigu.out=/tmp/aigu_calibration.csv test
 * </pre>
 *
 * <p>只读数据库；不写库、不采集、不发网络。
 */
class AiguCalibrationTest {

    private static final LocalDate EPOCH = LocalDate.of(1970, 1, 1);
    private static final Pattern STOCK = Pattern.compile(
        "\"code\"\\s*:\\s*\"([^\"]+)\".*?\"name\"\\s*:\\s*\"([^\"]+)\"");

    @Test
    @EnabledIfSystemProperty(named = "aigu.calibrate", matches = "true")
    void calibrate() throws Exception {
        String data = System.getProperty("aigu.data", "").strip();
        assertTrue(!data.isBlank(), "需要 -Daigu.data=<data 根目录>");
        LocalDate from = LocalDate.parse(System.getProperty("aigu.from", "2023-01-01"));
        LocalDate to = LocalDate.parse(System.getProperty("aigu.to", "2024-12-31"));
        int every = Math.max(1, Integer.parseInt(System.getProperty("aigu.every", "10")));
        int limitCodes = Math.max(0, Integer.parseInt(System.getProperty("aigu.limitCodes", "0")));
        Path out = Path.of(System.getProperty("aigu.out", "/tmp/aigu_calibration.csv"));

        AiguTuning tuning = tuningFromProps();
        String url = "jdbc:sqlite:" + Path.of(data, "quote.db");
        try (Connection conn = DriverManager.getConnection(url)) {
            var names = loadNames(Path.of(data, "market", "stocks.jsonl"));
            var codes = loadCodes(conn);
            if (limitCodes > 0 && codes.size() > limitCodes) {
                codes = new ArrayList<>(codes.subList(0, limitCodes));
            }
            var sampleDates = sampleDates(conn, from, to, every);
            var bench = loadBenchmark(conn, from.minusDays(500), to.plusDays(90));
            System.out.printf("calibration: codes=%d dates=%d tuning=%s%n",
                codes.size(), sampleDates.size(), tuning);

            long fromDay = day(from.minusDays(500));
            long toDay = day(to.plusDays(90));
            long rows = 0;
            long seen = 0;
            try (BufferedWriter w = Files.newBufferedWriter(out)) {
                w.write("channel,date,code,name,strength,fwd5,fwd20,fwd60,excess20,excess60,"
                    + "mae20,r1RangeDays,r1RangeWidthPct,r1VolumeRatio,r1DayRangePct,"
                    + "r1Last5,r1AtrPct,"
                    + "r4LowDiffPct,r4LeftSpan,r4RightSpan,r4SpanRatio,r4LeftRightVolumeRatio,"
                    + "r4NecklineBreakPct,r4BreakoutVolumeRatio,r4RightLowHold,r4RightAge,"
                    + "r1Active,supplyVeto,intradayVeto,overheadSupply,supplyDistancePct,"
                    + "r1Within5d,regime,direction\n");
                for (String code : codes) {
                    var name = names.getOrDefault(code, code);
                    if (isSt(name)) continue;
                    var bars = loadBars(conn, code, fromDay, toDay);
                    if (bars.size() < 80) continue;
                    seen++;
                    if (seen % 200 == 0) {
                        System.out.printf("  scanned %d codes, rows=%d%n", seen, rows);
                    }
                    for (LocalDate sample : sampleDates) {
                        int idx = indexOnOrBefore(bars, sample);
                        if (idx < 60 || idx >= bars.size()) continue;
                        if (!liquid(bars, idx)) continue;
                        int fwd20 = idx + 20;
                        if (fwd20 >= bars.size()) continue;

                        int n = idx + 1;
                        double[] o = new double[n], h = new double[n], l = new double[n],
                            c = new double[n], v = new double[n];
                        for (int i = 0; i < n; i++) {
                            var b = bars.get(i);
                            o[i] = b.open; h[i] = b.high; l[i] = b.low;
                            c[i] = b.close; v[i] = b.volume;
                        }
                        var a = AiguAnalyzer.analyze(o, h, l, c, v, -1, tuning);
                        var r4 = AiguAnalyzer.r4Metrics(h, l, c, v, n, tuning);
                        int bIdx = indexOnOrBefore(bench, sample);
                        Double bench20 = null;
                        Double bench60 = null;
                        if (bIdx >= 0 && bIdx + 20 < bench.size()) {
                            bench20 = bench.get(bIdx + 20).close / bench.get(bIdx).close - 1;
                        }
                        if (bIdx >= 0 && bIdx + 60 < bench.size()) {
                            bench60 = bench.get(bIdx + 60).close / bench.get(bIdx).close - 1;
                        }
                        Double fwd5 = forward(bars, idx, 5);
                        Double f20 = forward(bars, idx, 20);
                        Double f60 = forward(bars, idx, 60);
                        Double exc20 = f20 != null && bench20 != null ? f20 - bench20 : null;
                        Double exc60 = f60 != null && bench60 != null ? f60 - bench60 : null;
                        Double mae20 = mae(bars, idx, 20);

                        if (a.signals().r1BearishCongestion().active()) {
                            var p = a.primitives();
                            double dayRange = (h[n - 1] - l[n - 1]) / c[n - 1];
                            w.write(row("R1", sample, code, name,
                                a.signals().r1BearishCongestion().strength(),
                                fwd5, f20, f60, exc20, exc60, mae20,
                                p.rangeDays(), p.rangeWidthPct(), p.volumeRatio(), dayRange,
                                last5(h, l, c, v, n, p.rangeTop()), p.atrPct(),
                                null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null));
                            rows++;
                        }
                        if (r4.active()) {
                            int r1a = a.signals().r1BearishCongestion().active() ? 1 : 0;
                            int sup = a.signals().supplyVeto().active() ? 1 : 0;
                            int intra = a.signals().intradayVeto().active() ? 1 : 0;
                            int within5 = r1Within5(bars, idx, tuning) ? 1 : 0;
                            w.write(row("R4", sample, code, name, r4.strength(),
                                fwd5, f20, f60, exc20, exc60, mae20,
                                null, null, null, null, null, null,
                                r4.lowDiffPct(), r4.leftSpan(), r4.rightSpan(),
                                r4.spanRatio(), r4.leftRightVolumeRatio(),
                                r4.necklineBreakPct(), r4.breakoutVolumeRatio(),
                                r4.rightLowHold(), r4.rightAge(),
                                r1a, sup, intra, a.primitives().overheadSupply(),
                                a.primitives().supplyDistancePct(), within5,
                                a.regime().name(), a.direction().name()));
                            rows++;
                        }
                    }
                }
            }
            System.out.printf("calibration done: rows=%d out=%s%n", rows, out);
            assertTrue(rows > 0, "没有产生任何 R1/R4 事件，检查数据/日期范围");
        }
    }

    private static AiguTuning tuningFromProps() {
        var d = AiguTuning.DEFAULT;
        return new AiguTuning(
            intProp("aigu.r1K", d.r1PersistBars()),
            dblProp("aigu.r1Amp", d.r1AmplitudeAtrMult()),
            dblProp("aigu.r1Vol", d.r1VolumeMult()),
            dblProp("aigu.r1Width", d.r1MaxRangeWidth()),
            intProp("aigu.r1Min", d.r1MinRangeDays()),
            intProp("aigu.r1Max", d.r1MaxRangeDays()),
            dblProp("aigu.r1Top", d.r1CloseBelowTop()),
            dblProp("aigu.r4LowDiff", d.r4MaxLowDiff()),
            intProp("aigu.r4MinSpan", d.r4MinSpanBars()),
            dblProp("aigu.r4SpanRatio", d.r4MinSpanRatio()),
            dblProp("aigu.r4LeftVolMin", d.r4MinLeftVolumeRatio()),
            dblProp("aigu.r4LeftVol", d.r4MaxLeftVolumeRatio()),
            dblProp("aigu.r4Break", d.r4MinNecklineBreak()),
            dblProp("aigu.r4BreakMax", d.r4MaxNecklineBreak()),
            dblProp("aigu.r4Vol", d.r4MinBreakoutVolume()),
            dblProp("aigu.r4VolMax", d.r4MaxBreakoutVolume()),
            intProp("aigu.r4MaxAge", d.r4MaxRightAge()),
            dblProp("aigu.r4Hold", d.r4MinRightLowHold()));
    }

    private static int intProp(String k, int d) {
        return Integer.parseInt(System.getProperty(k, String.valueOf(d)));
    }

    private static double dblProp(String k, double d) {
        return Double.parseDouble(System.getProperty(k, String.valueOf(d)));
    }

    private static String row(String channel, LocalDate date, String code, String name,
                              double strength, Double fwd5, Double fwd20, Double fwd60,
                              Double exc20, Double exc60, Double mae20,
                              Integer r1Days, Double r1Width, Double r1Vol, Double r1Range,
                              String r1Last5, Double r1Atr,
                              Double r4LowDiff, Integer r4Left, Integer r4Right,
                              Double r4Span, Double r4LeftRight, Double r4Break,
                              Double r4Vol, Double r4Hold, Integer r4Age,
                              Integer r1Active, Integer supplyVeto, Integer intradayVeto,
                              Double overhead, Double supplyDist, Integer r1Within5,
                              String regime, String direction) {
        return String.join(",",
            channel, date.toString(), code, csv(name), fmt(strength),
            fmt(fwd5), fmt(fwd20), fmt(fwd60), fmt(exc20), fmt(exc60), fmt(mae20),
            integer(r1Days), fmt(r1Width), fmt(r1Vol), fmt(r1Range),
            r1Last5 == null ? "" : r1Last5, fmt(r1Atr),
            fmt(r4LowDiff), integer(r4Left), integer(r4Right), fmt(r4Span),
            fmt(r4LeftRight), fmt(r4Break), fmt(r4Vol), fmt(r4Hold), integer(r4Age),
            integer(r1Active), integer(supplyVeto), integer(intradayVeto),
            fmt(overhead), fmt(supplyDist), integer(r1Within5),
            regime == null ? "" : regime, direction == null ? "" : direction) + "\n";
    }

    private static String csv(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "\"\"")) + "\"";
    }

    private static String fmt(Double v) {
        return v == null || !Double.isFinite(v) ? "" : String.format(java.util.Locale.ROOT, "%.6f", v);
    }

    private static String fmt(double v) {
        return Double.isFinite(v) ? String.format(java.util.Locale.ROOT, "%.6f", v) : "";
    }

    private static String integer(Integer v) {
        return v == null ? "" : v.toString();
    }

    private static Map<String, String> loadNames(Path path) {
        var out = new HashMap<String, String>();
        if (!Files.exists(path)) return out;
        try {
            for (String line : Files.readAllLines(path)) {
                Matcher m = STOCK.matcher(line);
                if (m.find()) out.put(m.group(1), m.group(2));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean isSt(String name) {
        if (name == null || name.isBlank()) return true;
        String u = name.toUpperCase();
        return u.startsWith("ST") || u.startsWith("*ST") || u.startsWith("SST")
            || u.startsWith("S*ST") || u.startsWith("NST") || u.contains("退");
    }

    private static List<String> loadCodes(Connection conn) throws Exception {
        var out = new ArrayList<String>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT DISTINCT code FROM bars WHERE period='D' AND is_index=0 ORDER BY code");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static List<LocalDate> sampleDates(Connection conn, LocalDate from, LocalDate to,
                                               int every) throws Exception {
        var out = new ArrayList<LocalDate>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT DISTINCT d FROM bars WHERE period='D' AND is_index=0 "
                + "AND d BETWEEN ? AND ? ORDER BY d")) {
            ps.setLong(1, day(from));
            ps.setLong(2, day(to));
            try (ResultSet rs = ps.executeQuery()) {
                int i = 0;
                while (rs.next()) {
                    if (i++ % every == 0) out.add(date(rs.getLong(1)));
                }
            }
        }
        return out;
    }

    private static List<Bar> loadBars(Connection conn, String code, long fromDay, long toDay)
        throws Exception {
        var out = new ArrayList<Bar>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT d,o,h,l,c,v,amt FROM bars WHERE code=? AND period='D' AND is_index=0 "
                + "AND d BETWEEN ? AND ? ORDER BY d")) {
            ps.setString(1, code);
            ps.setLong(2, fromDay);
            ps.setLong(3, toDay);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Bar(rs.getLong(1), rs.getDouble(2), rs.getDouble(3),
                        rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getDouble(7)));
                }
            }
        }
        return out;
    }

    private static List<Bar> loadBenchmark(Connection conn, LocalDate from, LocalDate to)
        throws Exception {
        for (int index : new int[]{1, 0}) {
            var out = new ArrayList<Bar>();
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT d,c FROM bars WHERE code='000905' AND period='D' AND is_index=? "
                    + "AND d BETWEEN ? AND ? ORDER BY d")) {
                ps.setInt(1, index);
                ps.setLong(2, day(from));
                ps.setLong(3, day(to));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Bar(rs.getLong(1), 0, 0, 0, rs.getDouble(2), 0, 0));
                    }
                }
            }
            if (!out.isEmpty()) return out;
        }
        return List.of();
    }

    private static boolean liquid(List<Bar> bars, int idx) {
        double sum = 0;
        int n = 0;
        for (int i = Math.max(0, idx - 19); i <= idx; i++) {
            double amt = bars.get(i).amount;
            if (amt > 0) {
                sum += amt;
                n++;
            }
        }
        return n >= 10 && sum / n > 1000;
    }

    private static int indexOnOrBefore(List<Bar> bars, LocalDate date) {
        int lo = 0, hi = bars.size() - 1, ans = -1;
        long d = day(date);
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).day <= d) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    private static Double forward(List<Bar> bars, int idx, int n) {
        if (idx + n >= bars.size()) return null;
        double p0 = bars.get(idx).close;
        double p1 = bars.get(idx + n).close;
        return p0 > 0 ? p1 / p0 - 1 : null;
    }

    private static Double mae(List<Bar> bars, int idx, int n) {
        if (idx + n >= bars.size()) return null;
        double p0 = bars.get(idx).close;
        double low = Double.POSITIVE_INFINITY;
        for (int i = idx + 1; i <= idx + n; i++) low = Math.min(low, bars.get(i).low);
        return p0 > 0 ? low / p0 - 1 : null;
    }

    /** R1 是否在过去 5 个交易日内出现过（状态性敏感性，仅 R4 事件计算）。 */
    private static boolean r1Within5(List<Bar> bars, int idx, AiguTuning tuning) {
        for (int k = 1; k <= 5; k++) {
            int j = idx - k;
            if (j < 60) continue;
            int n = j + 1;
            double[] o = new double[n], h = new double[n], l = new double[n],
                c = new double[n], v = new double[n];
            for (int i = 0; i < n; i++) {
                var b = bars.get(i);
                o[i] = b.open; h[i] = b.high; l[i] = b.low;
                c[i] = b.close; v[i] = b.volume;
            }
            if (AiguAnalyzer.analyze(o, h, l, c, v, -1, tuning)
                .signals().r1BearishCongestion().active()) return true;
        }
        return false;
    }

    /** 最近 5 根的 (振幅, 量比, 收盘距区间上沿) —— 供离线扫描 R1 的 K/振幅/量能阈值。 */
    private static String last5(double[] h, double[] l, double[] c, double[] v,
                                int n, double rangeTop) {
        var sb = new StringBuilder();
        for (int k = 0; k < 5; k++) {
            int i = n - 1 - k;
            if (i < 1) break;
            double range = c[i] > 0 ? (h[i] - l[i]) / c[i] : 0;
            double vol = v[i] / Math.max(1e-9, avg(v, i - 21, i - 1));
            double closeTop = rangeTop > 0 ? c[i] / rangeTop - 1 : 0;
            if (sb.length() > 0) sb.append('|');
            sb.append(String.format(java.util.Locale.ROOT, "%.6f:%.6f:%.6f",
                range, vol, closeTop));
        }
        return sb.toString();
    }

    private static double avg(double[] a, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(a.length - 1, to);
        if (from > to) return 1;
        double sum = 0;
        for (int i = from; i <= to; i++) sum += a[i];
        return sum / (to - from + 1);
    }

    private static long day(LocalDate d) {
        return ChronoUnit.DAYS.between(EPOCH, d);
    }

    private static LocalDate date(long d) {
        return EPOCH.plusDays(d);
    }

    private record Bar(long day, double open, double high, double low,
                       double close, double volume, double amount) {}
}
