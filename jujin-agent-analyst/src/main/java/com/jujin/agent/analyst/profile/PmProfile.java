package com.jujin.agent.analyst.profile;

import com.jujin.agent.analyst.InvestStyleProfile;
import com.jujin.agent.data.port.DecisionHistoryPort;
import com.jujin.agent.data.port.DecisionHistoryPort.DecisionRecord;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个 PM 的**档案**：身份 + 判断史。
 *
 * <h2>为什么要有这个聚合</h2>
 * 素材本来就在，但是散装的：{@code InvestStyleProfile} 只是"配置"（CoreBelief/决策框架/风险偏好），
 * {@code decision_ledger} 只是"变更账本"。没有人以**"这位 PM 说过什么、后来怎样"**的视角
 * 把它们串起来 —— 于是每次复盘都得自己去 join，而且口径每次可能不同。
 *
 * <p>这借鉴的是 cindy 的伙伴设计，但**只借聚合，不借交互主体**：
 * <ul>
 *   <li>cindy：伙伴 = 身份（SOUL）+ 长期记忆 + canonical 时间线 + 可压缩上下文；</li>
 *   <li>我们：身份 = {@code InvestStyleProfile}（javadoc 里本来就写着 "the agent's soul"）、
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
    public static final int STATS_ROWS = DecisionHistoryPort.MAX_ROWS;

    private final DecisionHistoryPort history;

    @Inject
    public PmProfile(DecisionHistoryPort history) {
        this.history = history;
    }

    /**
     * 一个 PM 的完整档案。
     *
     * @param profile  身份（风格/理念/风险偏好/建议口吻）
     * @param timeline 最近若干条判断（含回填结果）
     * @param summary  统计口径见类注释
     */
    public record Dossier(InvestStyleProfile profile, List<DecisionRecord> timeline,
                          Summary summary, ConfidenceCalibrator.Calibration calibration,
                          List<DecisionRecord> stats) { }

    /**
     * 判断史统计。
     *
     * @param total      总条数
     * @param backfilled 已回填条数（能判断对错的那些）
     * @param byAction   各方向条数（BUY/SELL/HOLD…）
     * @param avgReturn  已回填决策的 T+N 平均收益（null = 一条都没回填）
     * @param hitRate    方向胜率（null = 样本不足或没有方向性决策）
     * @param verdict    一句话人话总结（"样本还太少" / "近 20 次方向判断 60% 正确"…）
     */
    public record Summary(int total, int backfilled, Map<String, Integer> byAction,
                          Double avgReturn, Double hitRate, String verdict) { }

    /** 取某个风格的档案；{@code styleId} 不认识时退回默认风格。 */
    public Dossier dossier(String accountId, String styleId, int limit) {
        return dossier(accountId, styleId, "diagnosis", limit);
    }

    /**
     * @param source 来源：{@code diagnosis}（默认，带 LLM 自评置信度）/ {@code backtest}
     *               （回测重放，无自评置信度，只能看胜率与收益）
     */
    public Dossier dossier(String accountId, String styleId, String source, int limit) {
        var style = InvestStyleProfile.of(styleId);
        var records = history.recentDecisions(accountId, style == null ? null : style.id(),
            source, limit);
        // 校准用的是**全部**回填历史（limit 只限制时间线展示条数）——
        // 拿最近 20 条去拟合曲线会随翻页变化，那不是校准，是抖动
        var all = history.recentDecisions(accountId, style == null ? null : style.id(),
            source, STATS_ROWS);
        // stats 就是 fit 用的那份全量：调用方（PM 接口）还要拿它算效果/样本外，
        // 不这里带出去就得再查一遍 —— 那正是"每请求读两遍两万行"的来源。
        return new Dossier(style, records, summarize(records), ConfidenceCalibrator.fit(all), all);
    }

    /** 某风格的全部历史（校准与效果统计要用全量，不能只看当前页）。 */
    public List<DecisionRecord> historyFor(String accountId, String styleId) {
        return historyFor(accountId, styleId, "diagnosis");
    }

    public List<DecisionRecord> historyFor(String accountId, String styleId, String source) {
        var style = InvestStyleProfile.of(styleId);
        return history.recentDecisions(accountId, style == null ? null : style.id(),
            source, STATS_ROWS);
    }

    /** 统计（纯函数，便于单测 —— 口径都在这里，别散到各个展示端）。 */
    public static Summary summarize(List<DecisionRecord> records) {
        if (records == null || records.isEmpty()) {
            return new Summary(0, 0, Map.of(), null, null, "还没有判断记录");
        }
        var byAction = new LinkedHashMap<String, Integer>();
        double sum = 0;
        int backfilled = 0;
        int directionalSamples = 0;
        int directionalHits = 0;

        for (var d : records) {
            byAction.merge(d.decision() == null ? "UNKNOWN" : d.decision().toUpperCase(), 1,
                Integer::sum);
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

        return new Summary(records.size(), backfilled, Map.copyOf(byAction), avg, hitRate,
            verdict(records.size(), backfilled, directionalSamples, directionalHits));
    }

    /** 方向：+1 看涨、-1 看跌、0 无方向。 */
    private static int direction(String decision) {
        if (decision == null) return 0;
        return switch (decision.toUpperCase()) {
            case "BUY", "ADD", "加仓", "买入" -> 1;
            case "SELL", "REDUCE", "减仓", "卖出", "清仓" -> -1;
            default -> 0;
        };
    }

    /** 一句话人话总结 —— 比一串数字更能说明"这个 PM 靠不靠谱"。 */
    private static String verdict(int total, int backfilled, int samples, int hits) {
        if (backfilled == 0) {
            return total + " 次判断，还没有回填结果 —— 现在只能看它怎么想，看不出准不准";
        }
        if (samples < MIN_SAMPLES_FOR_HIT_RATE) {
            return total + " 次判断，已回填 " + backfilled + " 次；方向样本只有 " + samples
                + " 条（低于 " + MIN_SAMPLES_FOR_HIT_RATE + " 条不给胜率 —— 几次全对不等于能打）";
        }
        int pct = Math.round(hits * 100f / samples);
        String tone = pct >= 60 ? "方向感不错" : pct >= 45 ? "接近抛硬币" : "方向判断需要复核";
        return total + " 次判断，已回填 " + backfilled + " 次；方向 " + samples + " 条里对 " + hits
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
    public record CalibrationEffect(double threshold, int rawSelected, Double rawHitRate,
                                    int calibratedSelected, Double calibratedHitRate,
                                    String verdict) { }

    public static CalibrationEffect effect(List<DecisionRecord> records,
                                           ConfidenceCalibrator.Calibration calibration,
                                           double threshold) {
        int rawN = 0, rawHits = 0, calN = 0, calHits = 0;
        for (var d : records) {
            if (!d.backfilled() || d.confidence() == null) continue;
            if (ConfidenceCalibrator.direction(d.decision()) == 0) continue;
            boolean hit = ConfidenceCalibrator.direction(d.decision()) > 0
                ? d.retAtHorizon() > 0 : d.retAtHorizon() < 0;
            if (d.confidence() >= threshold) {
                rawN++;
                if (hit) rawHits++;
            }
            if (calibration.calibrate(d.confidence()) >= threshold) {
                calN++;
                if (hit) calHits++;
            }
        }
        // **一条都没选出时给 null，不给 0%**：0% 会被读成"选出来的全错了"，
        // 而实际是"什么都没选" —— 这两种情况必须分清
        Double rawRate = rawN == 0 ? null : (double) rawHits / rawN;
        Double calRate = calN == 0 ? null : (double) calHits / calN;
        String verdict;
        if (rawN == 0 && calN == 0) {
            verdict = "没有置信度 ≥ " + threshold + " 的已回填判断，谈不上筛选效果";
        } else if (!calibration.applicable()) {
            verdict = "样本不足，未做校准 —— 两组数字相同是预期的";
        } else {
            verdict = "按原始分筛出 " + rawN + " 条（" + rate(rawRate) + "），按校准分筛出 "
                + calN + " 条（" + rate(calRate) + "）";
        }
        return new CalibrationEffect(threshold, rawN, rawRate, calN, calRate, verdict);
    }

    /**
     * **样本外**评估：用较早的那部分拟合校准，再看它在较晚的那部分上是否还成立。
     *
     * <p>为什么必须有这个：把每个桶映射成它自己的命中率、再用这个分去筛同一批数据，
     * 好结果是**算出来的**（几乎是恒等式）。样本内的数字再漂亮也不构成证据 ——
     * 只有"用过去校准、在后来兑现"才算。这条如果不好看，就该老实承认校准还没到位。
     *
     * @param trainRatio 前多少比例（按日期升序）用作训练（默认 0.6）
     */
    public static CalibrationEffect outOfSample(List<DecisionRecord> records, double threshold,
                                                double trainRatio) {
        var sorted = new java.util.ArrayList<>(records == null ? List.<DecisionRecord>of() : records);
        sorted.sort(java.util.Comparator.comparing(DecisionRecord::asOf,
            java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        int split = (int) Math.round(sorted.size() * Math.max(0.1, Math.min(0.9, trainRatio)));
        if (sorted.size() < 4 || split <= 0 || split >= sorted.size()) {
            return new CalibrationEffect(threshold, 0, null, 0, null,
                "样本太少，无法做样本外评估（需要至少 4 条，训练/验证各 2 条）");
        }
        var train = sorted.subList(0, split);
        var test = sorted.subList(split, sorted.size());
        var cal = ConfidenceCalibrator.fit(train);
        var e = effect(test, cal, threshold);
        String note = cal.applicable()
            ? "样本外（用前 " + split + " 条校准、后 " + test.size() + " 条验证）：" + e.verdict()
            : "训练段只有 " + split + " 条，不足以校准，样本外验证不成立";
        return new CalibrationEffect(e.threshold(), e.rawSelected(), e.rawHitRate(),
            e.calibratedSelected(), e.calibratedHitRate(), note);
    }

    private static String rate(Double v) {
        return v == null ? "无样本" : "胜率 " + Math.round(v * 100) + "%";
    }

    /** 便于展示：把记录按月份分组（"履历"读起来要有时间感）。 */
    public static Map<String, List<DecisionRecord>> byMonth(List<DecisionRecord> records) {
        var out = new LinkedHashMap<String, List<DecisionRecord>>();
        for (var d : records) {
            String key = d.asOf() == null ? "未知" : d.asOf().toString().substring(0, 7);
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
        }
        return out;
    }
}
