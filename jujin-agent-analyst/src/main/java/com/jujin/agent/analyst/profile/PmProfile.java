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
                          Summary summary) { }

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
        var style = InvestStyleProfile.of(styleId);
        var records = history.recentDecisions(accountId, style == null ? null : style.id(), limit);
        return new Dossier(style, records, summarize(records));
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
