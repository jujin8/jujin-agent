package com.jujin.agent.quant.strategy;

import java.util.ArrayList;
import java.util.List;
import com.jujin.agent.quant.contract.StockScore;

/**
 * aigu 买入门控判定 — <b>选股与回测共用的唯一事实源</b>（2026-10-20 正名：实际是
 * <b>强势股回调续涨</b>门控，不是"长期横盘 → 阴出 → 阳现"的基座反转）。
 *
 * <p>本类不判断牛熊，只回答"这只票此刻的量价形态是否合格"。判定必须是合取而非挑高分
 * ——任一条件不满足即淘汰，全市场都不满足时自然空仓（不买即空仓，无需额外的"空仓信号"）。
 *
 * <p>回测（{@code AiguStrategy}）与选股（{@code AiguSelectionService}、{@code /api/selection/aigu}）
 * 共用本类的阈值与判定，避免"回测认的形态"与"选股给的名单"两套口径漂移。
 *
 * <h3>语义边界（2026-10-20 语义审计实证，务必先读）</h3>
 * <ul>
 *   <li><b>"阴出"（回调）不是必要条件。</b>逆击分 = 回调深度（0-30，<b>仅当 20 日腿下跌</b>才给）
 *       + 突破力度（20+突破幅度×20）+ 量能确认（0-30）。没有回调时后两项合计可超 50 分，
 *       即<b>纯动量突破也能过门</b>（实测入场群体约 84% 的 20 日腿是上涨）。</li>
 *   <li><b>"突破"的参照物是 20 日回调期高点</b>——在上升趋势里它就是"创新高"。</li>
 *   <li><b>路线图门控放行高位</b>：60=洗盘回踩（250 日位置 &gt;70%）、80=主升浪都在
 *       {@code [15,80]} 内；低位吸筹(20) 要求 250 日位置 &lt;30% 且缩量。</li>
 *   <li><b>横盘几乎不参与</b>：{@code CONSOL_ZONE} 权重仅 0.03、检测窗口 60 日、要求"地量"。</li>
 * </ul>
 * 结论：本门控的<b>实际入场群体是"已涨过一段的高位股回调后再突破"</b>（回测 37 次入场中
 * 250 日位置 ≥70% 占 57%，有半年以上长期基座的仅 1/37）。若要改成"长期横盘 → 阴出 → 阳现"，
 * 那是行为变更，须重跑 12 起点网格重验基线（见 CHANGELOG 2026-10-20「aigu 语义审计与正名」）。
 *
 * <h3>五条件（合取）</h3>
 * <ol>
 *   <li><b>综合分门槛</b> {@code aiguScore ≥ gate}：艾古综合分（WAVE_POSITION/
 *       EFFECTIVE_VOLUME/VOL_PRICE_DIR/CONSOL_ZONE 等加权）。gate 常态 50，
 *       弱势区 55。单条件放过 58.6%，必须与其余条件合用。</li>
 *   <li><b>多头逆击确认</b> {@code counterStrike ≥ 50}：缩量回调后放量突破。
 *       "回调是假摔，真正的方向在逆击时刻确认"。实测仅 9.1% 满足——
 *       这是最强的一道过滤。</li>
 *   <li><b>无空头杀伤</b> {@code bearStrike ≤ 30}：无放量长阴/放量滞涨。
 *       "越是明确的买点越应及时回避风险"。50 = 无信号（既无趋势也无出击）。</li>
 *   <li><b>路线图位置</b> {@code roadmapStage ∈ [15, 80]}：排除出货(0)/退潮(5)，
 *       也排除主升末段(&gt;80)。艾古"跟着路线图走"。</li>
 *   <li><b>质量底线</b> {@code fundamentalScore ≥ 60}：艾古不依赖基本面选股，
 *       但"有基本面数据或数据缺失中性"是踩雷防线。</li>
 * </ol>
 *
 * <p>合取后 4978 只中仅剩十余只（约 0.2~0.6%）通过。对 holdCount≤4 的策略，
 * 候选池够用——宁缺毋滥，凑不齐就不开仓。
 *
 * <h3>阈值标定</h3>
 * 阈值不是拍脑袋，按 2026-09-28 全市场 4978 只实测分位数取：
 * <table border="1">
 *   <caption>实测分位数（4978 只，2026-09-28）</caption>
 *   <tr><th>字段</th><th>p25</th><th>p50</th><th>p75</th><th>p90</th><th>阈值</th></tr>
 *   <tr><td>aiguScore</td><td>48</td><td>51</td><td>56</td><td>63</td><td>≥50（弱势区 55）</td></tr>
 *   <tr><td>counterStrike</td><td>5</td><td>13</td><td>30</td><td>46</td><td>≥50</td></tr>
 *   <tr><td>bearStrike</td><td>50</td><td>50</td><td>50</td><td>50</td><td>≤30</td></tr>
 *   <tr><td>roadmapStage</td><td>20</td><td>25</td><td>39</td><td>43</td><td>15-80</td></tr>
 *   <tr><td>fundamentalScore</td><td>42</td><td>48</td><td>57</td><td>66</td><td>≥60</td></tr>
 * </table>
 */
public final class AiguPattern {

    /** 常态门槛（弱势区之外的综合分下限）。 */
    public static final double GATE_NORMAL = 50;

    /** 弱势区门槛 — 不降反升：形态不完美时宁可不做。 */
    public static final double GATE_WEAK = 55;

    /** 多头逆击下限（缩量回调后放量突破确认，p90=46）。 */
    public static final double COUNTER_STRIKE_MIN = 50;

    /** 空头杀伤上限（无放量长阴/放量滞涨）。 */
    public static final double BEAR_STRIKE_MAX = 30;

    /** 路线图阶段下限（低于 15 = 出货(0)/退潮(5)，不做）。 */
    public static final double ROADMAP_MIN = 15;

    /** 路线图阶段上限（高于 80 = 主升末段，性价比低）。 */
    public static final double ROADMAP_MAX = 80;

    /**
     * 质量底线（只防踩雷，不做基本面选股）。
     * 2026-10 由 40 上提：原 40 放过未盈利科创板小盘（星环科技-U/中巨芯-U 一类），
     * 2026 年震荡中单笔亏 -29%~-77%；抬到 60 后与 4 仓策略匹配。
     */
    public static final double FUNDAMENTAL_FLOOR = 60;

    private AiguPattern() {}

    /**
     * 弱势区判定 — 与回测 {@code AiguStrategy.assess} 同口径：
     * 基准 60 日回撤 &gt; 15% 或择时分 &lt; 35 即进入弱势区（入场门槛不降反升）。
     */
    public static boolean weakZone(double benchmarkDrawdown60d, double timingScore) {
        return benchmarkDrawdown60d > 0.15 || timingScore < 35;
    }

    /** 当前生效门槛（弱势区用更严的 {@link #GATE_WEAK}）。 */
    public static double gate(boolean weakZone) {
        return weakZone ? GATE_WEAK : GATE_NORMAL;
    }

    /** 五条件合取 — 全满足才算合格形态（实为"强势股回调续涨"形态，见类 javadoc 语义边界）。 */
    public static boolean matches(StockScore s, double gate) {
        return failures(s, gate).isEmpty();
    }

    /**
     * 未满足的条件（空列表 = 形态通过）。
     *
     * <p>返回中文条件名，供选股输出直接说明"为什么这只没被选中"——
     * 只给分数不给理由的名单是不可行动的。
     */
    public static List<String> failures(StockScore s, double gate) {
        var failed = new ArrayList<String>(5);
        if (s.aiguScore() < gate) {
            failed.add("综合分");
        }
        if (s.counterStrike() < COUNTER_STRIKE_MIN) {
            failed.add("多头逆击");
        }
        if (s.bearStrike() > BEAR_STRIKE_MAX) {
            failed.add("空头杀伤");
        }
        if (s.roadmapStage() < ROADMAP_MIN || s.roadmapStage() > ROADMAP_MAX) {
            failed.add("路线图");
        }
        if (s.fundamentalScore() < FUNDAMENTAL_FLOOR) {
            failed.add("基本面");
        }
        return failed;
    }
}
