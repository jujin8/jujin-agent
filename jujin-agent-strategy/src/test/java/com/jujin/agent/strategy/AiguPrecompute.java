package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.*;

/**
 * 为指定股票计算 PATTERN_123 和 COUNTER_STRIKE 新因子并打印。
 *
 * <p>用法: mvn -pl jujin-agent-strategy exec:java \
 *   -Dexec.mainClass=com.jujin.agent.strategy.AiguPrecompute \
 *   -Dexec.args="605589" -nsu -am
 */
public class AiguPrecompute {

    private static final double NEUTRAL = 50.0;

    public static void main(String[] args) throws Exception {
        String code = args.length > 0 ? args[0] : "605589";
        var home = Paths.get(System.getProperty("user.home"), ".jujin-agent");
        var klineStore = new KlineStore(home);  // KlineStore internally resolves market/kline
        var today = LocalDate.now();
        var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            today.minusDays(500), today);

        if (bars == null || bars.size() < 60) {
            System.out.println("K 线不足: " + (bars == null ? 0 : bars.size()) + " 根");
            return;
        }

        double p123 = clamp(pattern123Intensity(bars));
        double cs   = clamp(counterStrikeIntensity(bars));

        System.out.printf("圣泉集团 (%s)  K线: %d 根  截止: %s%n%n", code, bars.size(), today);
        System.out.printf("  PATTERN_123  (一二三法则):  %5.1f%n", p123);
        System.out.printf("  COUNTER_STRIKE (逆击信号):  %5.1f%n%n", cs);

        interpret(p123, cs, bars);
    }

    private static void interpret(double p123, double cs, List<KLineBar> bars) {
        double curClose = bars.get(bars.size() - 1).close().doubleValue();
        int n = bars.size();

        // 近20日价格变化
        double close20 = bars.get(n - 20).close().doubleValue();
        double chg20 = close20 > 0 ? (curClose - close20) / close20 * 100 : 0;

        System.out.println("═══ 解读 ═══");
        System.out.printf("  近20日涨跌: %+.1f%%%n", chg20);

        System.out.printf("  一二三法则: %.0f → ", p123);
        if (p123 >= 70) System.out.println("第三波末端(反转前兆) ⚠️");
        else if (p123 >= 50) System.out.println("结构中段(推进中)");
        else if (p123 >= 30) System.out.println("结构不完整");
        else System.out.println("无明显三浪结构");

        System.out.printf("  逆击信号:   %.0f → ", cs);
        if (cs >= 60) System.out.println("有逆击突破 ✅");
        else if (cs >= 35) System.out.println("弱逆击(部分条件满足)");
        else System.out.println("无逆击信号");

        // 计算量价背离和吸筹的简易指标
        double vol5 = 0, vol20 = 0;
        for (int i = n - 5; i < n; i++) vol5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
        vol5 /= 5; vol20 /= 20;
        double volRatio = vol20 > 0 ? vol5 / vol20 : 1;
        System.out.printf("  近5日/20日均量比: %.2f → %s%n", volRatio,
            volRatio > 1.3 ? "放量明显" : volRatio > 1.0 ? "温和放量" : "缩量");

        System.out.println();
        if (cs >= 50 && p123 >= 40) {
            System.out.println("✅ 综合: 形态结构+逆击信号达标，艾古策略可关注");
        } else if (cs >= 35 || p123 >= 40) {
            System.out.println("⏳ 综合: 部分信号达标，继续观察");
        } else {
            System.out.println("❌ 综合: 两个新因子均不达标，暂不宜入场");
        }
    }

    // ═══ 因子计算（与 FactorEngine 中实现一致） ═══

    static double pattern123Intensity(List<KLineBar> bars) {
        int n = bars.size();
        var peaks = new ArrayList<Integer>();
        var troughs = new ArrayList<Integer>();
        for (int i = 5; i < n - 5; i++) {
            double cur = bars.get(i).close().doubleValue();
            boolean isPeak = true, isTrough = true;
            for (int j = i - 5; j <= i + 5; j++) {
                if (j == i) continue;
                double v = bars.get(j).close().doubleValue();
                if (v >= cur) isPeak = false;
                if (v <= cur) isTrough = false;
            }
            if (isPeak) peaks.add(i);
            if (isTrough) troughs.add(i);
        }
        if (peaks.size() < 3 || troughs.size() < 2) return NEUTRAL;
        int pc = peaks.size();
        int p1 = peaks.get(pc - 3), p2 = peaks.get(pc - 2), p3 = peaks.get(pc - 1);
        double v1 = bars.get(p1).close().doubleValue();
        double v2 = bars.get(p2).close().doubleValue();
        double v3 = bars.get(p3).close().doubleValue();
        if (!(v1 < v2 && v2 < v3)) return NEUTRAL;
        var rTroughs = new ArrayList<Integer>();
        for (int t : troughs) if (t > p1 && t < p3) rTroughs.add(t);
        boolean troughsRising = true;
        for (int i = 1; i < rTroughs.size(); i++) {
            if (bars.get(rTroughs.get(i)).close().doubleValue()
                < bars.get(rTroughs.get(i - 1)).close().doubleValue()) {
                troughsRising = false; break;
            }
        }
        if (!troughsRising) return 40;
        double curClose = bars.get(n - 1).close().doubleValue();
        double w3Progress = v2 > 0 ? (curClose - v2) / (v3 - v2) : 0.5;
        double w3Size = (v3 - v2) / v2;
        double w1Size = (v2 - v1) / v1;
        double exhaustRatio = w1Size > 0.01 ? w3Size / w1Size : 1;
        return clamp(clamp(Math.min(w3Progress, 1.5) / 1.5 * 100) * 0.4
            + clamp(Math.min(exhaustRatio, 2.0) / 2.0 * 100) * 0.6);
    }

    static double counterStrikeIntensity(List<KLineBar> bars) {
        int n = bars.size();
        int lookback = Math.min(20, n);
        double pbStart = bars.get(n - lookback).close().doubleValue();
        double pbEnd = bars.get(n - 5).close().doubleValue();
        double pbRet = pbStart > 0 ? (pbEnd - pbStart) / pbStart : 0;
        double volEarly = 0, volLate = 0;
        for (int i = n - lookback; i < n - lookback + 5; i++) volEarly += bars.get(i).volume();
        for (int i = n - 10; i < n - 5; i++) volLate += bars.get(i).volume();
        volEarly /= 5; volLate /= 5;
        boolean volContracting = volEarly > 0 && volLate < volEarly * 0.85;
        double strikeStart = bars.get(n - 5).close().doubleValue();
        double strikeEnd = bars.get(n - 1).close().doubleValue();
        double strikeRet = strikeStart > 0 ? (strikeEnd - strikeStart) / strikeStart : 0;
        double volStrike = 0, volStrikeAvg = 0;
        for (int i = n - 5; i < n; i++) volStrike += bars.get(i).volume();
        for (int i = n - 20; i < n - 5; i++) volStrikeAvg += bars.get(i).volume();
        volStrike /= 5; volStrikeAvg /= 15;
        double volBurst = volStrikeAvg > 0 ? volStrike / volStrikeAvg : 1;
        double resistanceHigh = 0;
        for (int i = n - lookback; i < n - 5; i++) {
            double h = bars.get(i).high().doubleValue();
            if (h > resistanceHigh) resistanceHigh = h;
        }
        double score = 0;
        if (pbRet < 0 && pbRet > -0.15 && volContracting) {
            score += clamp(Math.abs(pbRet) / 0.15 * 30);
        } else if (pbRet < -0.15) score += 10;
        if (strikeRet > 0 && strikeEnd > resistanceHigh) {
            double breakPct = resistanceHigh > 0 ? (strikeEnd - resistanceHigh) / resistanceHigh : 0;
            score += clamp(20 + breakPct / 0.03 * 20);
        } else if (strikeRet > 0.02) score += clamp(strikeRet / 0.08 * 20);
        if (volBurst > 1.3) score += clamp(30);
        else if (volBurst > 1.0) score += clamp((volBurst - 1.0) / 0.3 * 30);
        else score += 5;
        return clamp(score);
    }

    private static double clamp(double v) { return Math.max(0, Math.min(100, v)); }
}
