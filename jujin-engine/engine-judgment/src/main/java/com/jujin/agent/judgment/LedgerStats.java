package com.jujin.agent.judgment;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.ledger.port.AttributionStorePort;
import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 账本统计 —— 把"已回填的结果"变成"能读的结论"。
 *
 * <p>回填只让数据**可用**，还差这一步才算**可用**：用户要的是
 * "这个策略准不准""置信度 80 是不是真的 80%"，不是一行行 ret/excess。
 *
 * <p><b>三个口径必须显式，否则数字会被读错</b>：
 * <table>
 *   <tr><th>口径</th><th>本实现</th><th>为什么</th></tr>
 *   <tr><td>方向正确</td><td>BUY/OVERWEIGHT 期望 {@code ret>0}；SELL/UNDERWEIGHT 期望 {@code ret<0}；
 *       <b>HOLD 不计入</b></td><td>HOLD 没有方向预期，把它算进去会稀释胜率、也会被读成"看对了"</td></tr>
 *   <tr><td>超额正确</td><td>{@code excess > 0}</td>
 *       <td>与方向分开：牛市里看多几乎必对，但那不代表有超额能力</td></tr>
 *   <tr><td>样本充分性</td><td>&lt; {@value #MIN_SAMPLES} 条标 {@code insufficient}</td>
 *       <td>1 条样本也能算出"100% 胜率"，那是噪声不是结论</td></tr>
 * </table>
 *
 * <p><b>置信度校准</b>：把 {@code confidence} 分桶，对比"宣称置信度"与"实际方向正确率"。
 * 若 80+ 桶的实际正确率只有 55%，那说明**置信度这个数在骗人** ——
 * 这是比任何 prompt 调整都重要的发现，也是账本存在的最终目的。
 */
public final class LedgerStats {

    /** 少于此样本数不给结论（只给数字 + insufficient 标记）。 */
    public static final int MIN_SAMPLES = 10;

    /** 单次最多统计多少条（与 DecisionHistoryPort.MAX_ROWS 同量级，避免静默截断）。 */
    public static final int MAX_ROWS =
        com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS;

    /** 一组样本的统计。 */
    public record Bucket(String key, int samples, int directional, double directionHitRate,
                         int excessSamples, double excessHitRate, double avgRet, double avgExcess,
                         double avgMae, double worstMae, Double avgConfidence, boolean sufficient) {}

    /** 置信度校准的一格。 */
    public record Calibration(String band, int samples, double claimedAvg, double actualHitRate,
                              boolean sufficient) {}

    /**
     * 整体结论。
     *
     * @param totalRows        已回填总条数
     * @param directionalTotal 有方向预期的条数（HOLD 除外）
     * @param byStrategy       按策略
     * @param byHorizon        按持有期
     * @param calibration      置信度校准
     * @param notes            必须读的说明（口径、样本不足、HOLD 被排除等）
     * @param qualityCounts    按质量档位的计数（含被排除的 FAILED/DEGRADED/UNKNOWN）
     * @param unknownConfidenceRows 质量可用但 confidence=0 的条数（参与方向/收益，不参与校准）
     */
    public record Summary(int totalRows, int excludedRows, int directionalTotal,
                          List<Bucket> byStrategy, List<Bucket> byHorizon,
                          List<Calibration> calibration, List<String> notes,
                          Map<String, Integer> qualityCounts, int unknownConfidenceRows) {}

    /** 来源：真实诊断（默认；有自评置信度，可做校准）。 */
    public static final String SOURCE_DIAGNOSIS = "diagnosis";
    /** 来源：历史回测（策略规则；不能与真实诊断混成一张准确率表）。 */
    public static final String SOURCE_BACKTEST = "backtest";
    /** 报告可选来源；`all` 仅内部/显式查询用，不作为默认。 */
    public static final java.util.List<String> SOURCES =
        java.util.List.of(SOURCE_DIAGNOSIS, SOURCE_BACKTEST);

    private final AttributionStorePort ledger;

    @Inject
    public LedgerStats(AttributionStorePort ledger) {
        this.ledger = ledger;
    }

    /** 某账户的**真实诊断**账本统计（**不跨账户聚合**：别人的准确率不是你的）。 */
    public Summary compute(String accountId) {
        return compute(accountId, SOURCE_DIAGNOSIS);
    }

    /**
     * 按来源统计。默认真实诊断；{@code backtest} 单独看，避免回测样本冒充实盘准确率。
     *
     * @param source diagnosis / backtest；null/空 = 全部（只给明确的“全部”视图用）
     */
    public Summary compute(String accountId, String source) {
        String normalized = normalizeSource(source);
        var rows = ledger.backfilledDecisions(accountId, normalized, MAX_ROWS);
        var summary = computeOf(rows);
        if (rows.size() < MAX_ROWS) return summary;
        var notes = new ArrayList<>(summary.notes());
        notes.add("已回填决策达到单次统计上限 " + MAX_ROWS + " 条，统计窗口可能被截断。");
        return new Summary(summary.totalRows(), summary.excludedRows(), summary.directionalTotal(),
            summary.byStrategy(), summary.byHorizon(), summary.calibration(), List.copyOf(notes),
            summary.qualityCounts(), summary.unknownConfidenceRows());
    }

    /** 来源归一：空 = 全部；非法值直接失败，避免拼错词静默得到“没有数据”。 */
    public static String normalizeSource(String source) {
        if (source == null || source.isBlank() || "all".equalsIgnoreCase(source.strip())) {
            return null;
        }
        String s = source.strip().toLowerCase(java.util.Locale.ROOT);
        if (SOURCES.contains(s)) return s;
        throw new IllegalArgumentException("source 只能是 " + SOURCES + " 或 all，收到: " + source);
    }

    static Summary computeOf(List<LedgerModels.LedgerRow> rows) {
        var notes = new ArrayList<String>();
        var qualityCounts = new TreeMap<String, Integer>();
        for (var r : rows) {
            qualityCounts.merge(r.quality() == null ? "UNKNOWN" : r.quality(), 1, Integer::sum);
        }
        var usable = rows.stream()
            .filter(r -> DecisionRecord.qualityUsable(r.quality()))
            .toList();
        int unknownConfidence = 0;
        for (var r : usable) {
            if (!DecisionRecord.confidenceKnown(r.confidence())) unknownConfidence++;
        }
        int excluded = rows.size() - usable.size();
        int directionTotal = 0;

        var byStrategy = new TreeMap<String, List<LedgerModels.LedgerRow>>();
        // 按**数值**分组：用 TreeMap<String> 会排成 h120 < h40（字典序），
        // 展示时"40 天"排在"120 天"后面，读起来像乱了
        var byHorizon = new TreeMap<Integer, List<LedgerModels.LedgerRow>>();
        for (var r : usable) {
            byStrategy.computeIfAbsent(r.strategy() == null || r.strategy().isBlank()
                ? "(unknown)" : r.strategy(), k -> new ArrayList<>()).add(r);
            byHorizon.computeIfAbsent(r.horizonDays(), k -> new ArrayList<>()).add(r);
            if (expectation(r.decision()) != 0) directionTotal++;
        }

        var sBuckets = new ArrayList<Bucket>();
        byStrategy.forEach((k, v) -> sBuckets.add(bucket(k, v)));
        var hBuckets = new ArrayList<Bucket>();
        byHorizon.forEach((k, v) -> hBuckets.add(bucket("h" + k, v)));

        var calibration = calibrate(usable);

        if (usable.isEmpty()) {
            notes.add("没有任何已回填的可用决策 —— 回填需要等决策到期（按策略持仓周期）。");
            if (excluded > 0) {
                notes.add("另有 " + excluded + " 条已回填但质量不可用（FAILED/DEGRADED/UNKNOWN），"
                    + "已排除，未计入胜率。");
            }
        } else {
            int hold = usable.size() - directionTotal;
            if (hold > 0) {
                notes.add("HOLD 共 " + hold + " 条未计入方向胜率（它没有方向预期，计入会稀释/误读）。");
            }
            if (excluded > 0) {
                notes.add("已排除 " + excluded + " 条质量不可用/未知的决策，不参与胜率与校准。");
            }
            if (directionTotal > 0 && directionTotal < MIN_SAMPLES) {
                notes.add("有方向样本仅 " + directionTotal + " 条（<" + MIN_SAMPLES
                    + "），下面的比例只作参考，不足以当结论。");
            }
            notes.add("「方向正确」= BUY/OVERWEIGHT 期望涨、SELL/UNDERWEIGHT 期望跌；"
                + "「超额正确」= 跑赢策略基准 —— 两者分开看，牛市里看多几乎必对，但那不是能力。");
        }

        if (unknownConfidence > 0) {
            notes.add("另有 " + unknownConfidence + " 条质量可用但 confidence=0（未知），"
                + "参与方向/收益，不参与平均置信度与校准。");
        }

        return new Summary(usable.size(), excluded, directionTotal, List.copyOf(sBuckets),
            List.copyOf(hBuckets), calibration, List.copyOf(notes),
            Map.copyOf(qualityCounts), unknownConfidence);
    }

    // ── 单个分组 ────────────────────────────────────────────

    static Bucket bucket(String key, List<LedgerModels.LedgerRow> rows) {
        int dirHit = 0, dirN = 0, excN = 0, excHit = 0;
        double retSum = 0; int retN = 0;
        double excSum = 0;
        double maeSum = 0; int maeN = 0;
        double worstMae = 0;
        double confSum = 0; int confN = 0;

        for (var r : rows) {
            int exp = expectation(r.decision());
            if (exp != 0 && r.ret() != null) {
                dirN++;
                if (exp > 0 ? r.ret() > 0 : r.ret() < 0) dirHit++;
            }
            if (r.ret() != null) { retSum += r.ret(); retN++; }
            if (r.excess() != null) {
                excN++;
                excSum += r.excess();
                if (r.excess() > 0) excHit++;
            }
            if (r.mae() != null) {
                maeN++;
                maeSum += r.mae();
                worstMae = Math.min(worstMae, r.mae());
            }
            if (r.confidence() != null && r.confidence() > 0) {
                confSum += normalizeConfidence(r.confidence());
                confN++;
            }
        }

        return new Bucket(key, rows.size(), dirN,
            dirN == 0 ? -1 : (double) dirHit / dirN,
            excN, excN == 0 ? -1 : (double) excHit / excN,
            retN == 0 ? -1 : retSum / retN,
            excN == 0 ? -1 : excSum / excN,
            maeN == 0 ? 0 : maeSum / maeN,
            worstMae,
            // 与 directionHitRate 等比例字段统一为 0–1；前端/TUI/导出都按比例格式化。
            // 历史行两种单位并存，normalizeConfidence 先归一到 0–100，再除以 100。
            confN == 0 ? null : confSum / confN / 100.0,
            rows.size() >= MIN_SAMPLES);
    }

    // ── 置信度校准 ──────────────────────────────────────────

    /**
     * 置信度归一化到 **0–100**。
     *
     * <p>真实库里两种单位**已经并存**（`70.0` 来自诊断，`0.82` 来自早期手工/脚本写入）——
     * 说明这个单位从来没被钉死过。不归一的话，`0.85` 会被分进 "<50" 桶、
     * 算出"宣称置信度 0.85%" 这种荒谬数字，**而且不会报错**。
     *
     * <p>规范口径是 0–100，写入侧由 {@code DiagnosisStore} 保证；
     * 这里对 ≤1 的值按"分数"解释并放大，兼容历史数据。
     */
    static double normalizeConfidence(double raw) {
        return raw <= 1.0 ? raw * 100.0 : raw;
    }

    /** 分桶：<50 / 50-60 / 60-70 / 70-80 / 80-90 / 90+。 */
    static List<Calibration> calibrate(List<LedgerModels.LedgerRow> rows) {
        var bands = new LinkedHashMap<String, List<LedgerModels.LedgerRow>>();
        for (var r : rows) {
            if (r.confidence() == null || r.confidence() <= 0) continue;
            if (expectation(r.decision()) == 0 || r.ret() == null) continue;   // 只用有方向预期的
            bands.computeIfAbsent(bandOf(normalizeConfidence(r.confidence())), k -> new ArrayList<>()).add(r);
        }
        var out = new ArrayList<Calibration>();
        bands.forEach((band, list) -> {
            int hit = 0;
            double claimed = 0;
            for (var r : list) {
                int exp = expectation(r.decision());
                claimed += normalizeConfidence(r.confidence());
                if (exp > 0 ? r.ret() > 0 : r.ret() < 0) hit++;
            }
            out.add(new Calibration(band, list.size(), claimed / list.size(),
                (double) hit / list.size(), list.size() >= MIN_SAMPLES));
        });
        return List.copyOf(out);
    }

    static String bandOf(double confidence) {
        if (confidence < 50) return "<50";
        if (confidence < 60) return "50-60";
        if (confidence < 70) return "60-70";
        if (confidence < 80) return "70-80";
        if (confidence < 90) return "80-90";
        return "90+";
    }

    /**
     * 决策的方向预期：+1 期望涨、-1 期望跌、0 无方向预期。
     *
     * <p>返回 0 的（HOLD / 未知）**不参与方向胜率** —— 这是本类最容易搞错的一处。
     */

    static int expectation(String decision) {
        // 单一实现：方向词汇（含 OVERWEIGHT/UNDERWEIGHT）只在这里定义一次
        return com.jujin.agent.storage.port.DecisionDirection.of(decision);
    }

    /** 便捷：给 handler 用的 Map 视图。 */
    public static Map<String, Object> toMap(Summary s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("totalRows", s.totalRows());
        m.put("excludedRows", s.excludedRows());
        m.put("qualityCounts", s.qualityCounts());
        m.put("unknownConfidenceRows", s.unknownConfidenceRows());
        m.put("directionalTotal", s.directionalTotal());
        m.put("byStrategy", s.byStrategy().stream().map(LedgerStats::bucketToMap).toList());
        m.put("byHorizon", s.byHorizon().stream().map(LedgerStats::bucketToMap).toList());
        m.put("calibration", s.calibration().stream().map(c -> Map.of(
            "band", c.band(), "samples", c.samples(),
            "claimedAvgPercent", c.claimedAvg(), "actualHitRate", c.actualHitRate(),
            "sufficient", c.sufficient())).toList());
        m.put("notes", s.notes());
        return m;
    }

    private static Map<String, Object> bucketToMap(Bucket b) {
        var m = new LinkedHashMap<String, Object>();
        m.put("key", b.key());
        m.put("samples", b.samples());
        m.put("directionHitRate", b.directionHitRate());
        m.put("excessHitRate", b.excessHitRate());
        m.put("avgRet", b.avgRet());
        m.put("avgExcess", b.avgExcess());
        m.put("avgMae", b.avgMae());
        m.put("worstMae", b.worstMae());
        m.put("avgConfidence", b.avgConfidence());
        m.put("sufficient", b.sufficient());
        return m;
    }
}
