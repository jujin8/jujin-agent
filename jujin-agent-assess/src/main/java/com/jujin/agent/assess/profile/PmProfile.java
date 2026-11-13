package com.jujin.agent.assess.profile;

import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.judgment.ConfidenceCalibrator;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个 PM 的**档案**：身份 + 判断史。
 *
 * <h2>为什么要有这个聚合</h2>
 * 素材本来就在，但是散装的：{@code InvestStyle} 只是"配置"（CoreBelief/决策框架/风险偏好），
 * {@code decision_ledger} 只是"变更账本"。没有人以**"这位 PM 说过什么、后来怎样"**的视角
 * 把它们串起来 —— 于是每次复盘都得自己去 join，而且口径每次可能不同。
 *
 * <p>这借鉴的是 cindy 的伙伴设计，但**只借聚合，不借交互主体**：
 * <ul>
 *   <li>cindy：伙伴 = 身份（SOUL）+ 长期记忆 + canonical 时间线 + 可压缩上下文；</li>
 *   <li>我们：身份 = {@code InvestStyle}（javadoc 里本来就写着 "the agent's soul"）、
 *       记忆 = {@code DiagnosisMemory}、时间线 = 本类。</li>
 * </ul>
 * 刻意**不**做的：让 PM 成为用户可直接对话的主体、让它自主取数。
 * 投顾里 PM 需要的是"可校准"，不是"可信人格"——人格连续会让人（和模型）为了不打脸而坚持错判。
 *
 * <h2>口径（这些数字被用来判断"准不准"，所以必须先说清）</h2>
 * <ul>
 *   <li><b>未回填的决策不进胜率</b>：诊断当天不可能知道未来收益，把 null 当 0 会把刚下的判断
 *       算成"零收益"。</li>
 *   <li><b>胜率按方向算</b>：BUY/加仓 看正收益，SELL/减仓 看负收益（踏对方向才算对），
 *       HOLD 不计入胜率（"不动"没有可证伪的方向）。</li>
 *   <li><b>样本少于 10 条不给胜率</b>：3 次全对就是 100%，这种数字比没有更有害。</li>
 * </ul>
 */
public final class PmProfile {

    /** 胜率的最小样本数 —— 低于它只说条数，不给百分比。 */
    public static final int MIN_SAMPLES_FOR_HIT_RATE = 10;

    /**
     * 统计口径读取的行数 —— 要的不是"最近一页"，而是**整段历史**（上限 2 万，触顶会告警）。
     *
     * <p>校准、筛选效果、样本外验证都是"用过去拟合、看后来兑现"，
     * 只要窗口固定（无论是 20 条还是 500 条），结论就会随新数据滑动：
     * 同一批历史，今天算出一个胜率，明天又算出另一个，而两边的标签都叫"全量校准"。
     * 所以这里按端口上限要，宁可多读几千行小记录。
     */
    /** 决策来源：真实诊断（带 LLM 自评置信度）。 */
    public static final String SOURCE_DIAGNOSIS = "diagnosis";
    /** 决策来源：回测重放（策略规则，没有自评置信度）。 */
    public static final String SOURCE_BACKTEST = "backtest";
    /** 合法来源集合（HTTP 参数校验与默认值都从这里取）。 */
    public static final java.util.List<String> SOURCES =
        java.util.List.of(SOURCE_DIAGNOSIS, SOURCE_BACKTEST);

    /** 校准效果评估用的"高置信"阈值（0–1 口径）。 */
    public static final double DEFAULT_THRESHOLD = 0.7;
    /** 样本外评估的训练段占比。 */
    public static final double DEFAULT_TRAIN_RATIO = 0.6;

    private final DecisionHistoryPort history;

    @Inject
    public PmProfile(DecisionHistoryPort history) {
        this.history = history;
    }

    /**
     * 一个 PM 的完整档案。
     *
     * @param style    身份（流派定义：看什么最重 / 能亏多少 / 持多久 / 什么语气）
     * @param timeline 最近若干条判断（含回填结果）
     * @param summary  统计口径见类注释
     */
    public record Dossier(InvestStyle style, List<DecisionRecord> timeline,
                          Summary summary, ConfidenceCalibrator.Calibration calibration,
                          ConfidenceCalibrator.SelectionComparison effect,
                          ConfidenceCalibrator.SelectionComparison outOfSample) { }

    /**
     * 判断史统计。
     *
     * @param total      总条数
     * @param backfilled 已回填条数（能判断对错的那些）
     * @param byAction   各方向条数（BUY/SELL/HOLD…）
     * @param avgReturn  已回填决策的 T+N 平均收益（null = 一条都没回填）
     * @param hitRate    方向胜率（null = 样本不足或没有方向性决策）
     * @param verdict    一句话人话总结（"样本还太少" / "近 20 次方向判断 60% 正确"…）
     * @param excluded   质量不可用/未知、未进入胜率的条数
     * @param qualityCounts 按质量档位的计数（含被排除的）
     * @param unknownConfidence 质量可用但 confidence=0 的条数（参与胜率，不参与校准）
     */
    public record Summary(int total, int backfilled, Map<String, Integer> byAction,
                          Double avgReturn, Double hitRate, String verdict,
                          int excluded, Map<String, Integer> qualityCounts,
                          int unknownConfidence) { }


    /**
     * @param source 来源：{@code diagnosis}（默认，带 LLM 自评置信度）/ {@code backtest}
     *               （回测重放，无自评置信度，只能看胜率与收益）
     */
    public Dossier dossier(String accountId, String styleId, String source, int limit) {
        var style = InvestStyle.of(styleId);
        // **只读一次**：统计口径要整段历史，展示只是它的前 limit 条（store 按 as_of DESC 返回，
        // 前段就是最新）。原来读两遍、summary 还用了展示窗口那份 —— 同一个响应里两个窗口，
        // 而标签写着"全量"。
        var all = history.recentDecisions(accountId, style.id(), source,
            DecisionHistoryPort.MAX_ROWS);
        var timeline = all.subList(0, Math.min(Math.max(limit, 1), all.size()));
        var calibration = ConfidenceCalibrator.fit(all);
        return new Dossier(style, List.copyOf(timeline), summarize(all), calibration,
            ConfidenceCalibrator.effect(all, calibration, DEFAULT_THRESHOLD),
            ConfidenceCalibrator.outOfSample(all, DEFAULT_THRESHOLD, DEFAULT_TRAIN_RATIO));
    }


    /** 统计（纯函数，便于单测 —— 口径都在这里，别散到各个展示端）。 */
    public static Summary summarize(List<DecisionRecord> records) {
        if (records == null || records.isEmpty()) {
            return new Summary(0, 0, Map.of(), null, null, "还没有判断记录",
                0, Map.of(), 0);
        }
        var byAction = new LinkedHashMap<String, Integer>();
        var qualityCounts = new LinkedHashMap<String, Integer>();
        double sum = 0;
        int backfilled = 0;
        int directionalSamples = 0;
        int directionalHits = 0;
        int excluded = 0;
        int unknownConfidence = 0;

        for (var d : records) {
            qualityCounts.merge(d.quality() == null ? "UNKNOWN" : d.quality(), 1, Integer::sum);
            if (!d.qualityUsable()) { excluded++; continue; }
            if (!d.confidenceKnown()) unknownConfidence++;
            byAction.merge(d.decision() == null ? "UNKNOWN"
                    : d.decision().toUpperCase(java.util.Locale.ROOT), 1, Integer::sum);
            if (!d.backfilled()) continue;
            backfilled++;
            sum += d.retAtHorizon();
            int dir = direction(d.decision());
            if (dir == 0) continue;                      // HOLD：没有可证伪的方向
            directionalSamples++;
            if (dir > 0 ? d.retAtHorizon() > 0 : d.retAtHorizon() < 0) directionalHits++;
        }

        Double avg = backfilled == 0 ? null : sum / backfilled;
        Double hitRate = directionalSamples < MIN_SAMPLES_FOR_HIT_RATE
            ? null : (double) directionalHits / directionalSamples;

        // 用不可变 LinkedHashMap 保序：Map.copyOf 会让前端的 BUY/SELL/HOLD 顺序随机变
        return new Summary(records.size(), backfilled,
            java.util.Collections.unmodifiableMap(new LinkedHashMap<>(byAction)), avg, hitRate,
            verdict(records.size(), backfilled, directionalSamples, directionalHits, excluded),
            excluded, java.util.Collections.unmodifiableMap(qualityCounts), unknownConfidence);
    }

    /** 方向：+1 看涨、-1 看跌、0 无方向 —— 单一实现在 {@code DecisionDirection}。 */
    private static int direction(String decision) {
        return com.jujin.agent.storage.port.DecisionDirection.of(decision);
    }

    /** 一句话人话总结 —— 比一串数字更能说明"这个 PM 靠不靠谱"。 */
    private static String verdict(int total, int backfilled, int samples, int hits,
                                  int excluded) {
        if (backfilled == 0) {
            String base = total + " 次判断，还没有可用的回填结果 —— 现在只能看它怎么想，看不出准不准";
            return excluded > 0
                ? base + "；另有 " + excluded + " 条质量不可用/未知，已排除"
                : base;
        }
        if (samples < MIN_SAMPLES_FOR_HIT_RATE) {
            return total + " 次判断，已回填 " + backfilled + " 次；方向样本只有 " + samples
                + " 条（低于 " + MIN_SAMPLES_FOR_HIT_RATE + " 条不给胜率 —— 几次全对不等于能打）";
        }
        int pct = Math.round(hits * 100f / samples);
        String tone = pct >= 60 ? "方向感不错" : pct >= 45 ? "接近抛硬币" : "方向判断需要复核";
        return total + " 次判断，已回填 " + backfilled + " 次"
            + (excluded > 0 ? "（另有 " + excluded + " 条质量不可用/未知已排除）" : "")
            + "；方向 " + samples + " 条里对 " + hits
            + " 条（" + pct + "%）—— " + tone;
    }

    /**
     * **校准效果**：按原始置信度 vs 按校准置信度，各自筛出"高置信"那批的胜率。
     *
     * <p>这是"胜率变化"唯一诚实的度量方式。整体平移不会改变排序，所以不能拿
     * "全部决策的平均胜率"来说事 —— 那在校准前后一模一样。真正的差别在于：
     * **用校准后的分数去筛，选出来的那批是不是更准**。
     *
     * @param threshold 高置信阈值（默认 0.7）
     */


}
