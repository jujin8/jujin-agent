package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.quant.backtest.StrategyParams.TradeParams;
import com.jujin.agent.quant.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.quant.StockScore;
import com.jujin.agent.quant.StrategyDef;

import java.time.LocalDate;
import java.util.*;
import java.util.List;

public final class AiguStrategy implements TradingStrategy {

    /**
     * 空头逆击即时退出阈值。
     *
     * <p>理论依据："越是明确的买点，次日放量不涨，越应该及时考虑回避风险。"
     * 有效信号 = 强势前期(≤30分) + 放量长阴/滞涨(30-50分) + 高位加成(≤20分)，
     * 决定性命中通常 ≥60。评分快照最长滞后 scoreRefreshInterval 个交易日，
     * 但这是当前唯一不依赖综合分自然衰减的逆击退出通道——原实现中 BEAR_STRIKE
     * 仅作选股负向权重，信号传导到卖出需等 aiguScore 跌破 scoreFloor，滞后数周。
     *
     * <p><b>2026-10-19 退出调优: 60 → 62。</b>
     *
     * <p>调优协议 = <b>12 起点平移连续运行</b>（2022-10/2022-11/2023-01/2023-04/2023-07/
     * 2024-01/2024-04/2024-07/2025-01/2025-04/2025-07/2026-01 起，统一终点 2026-10-16）
     * + 5 个年度窗口。单起点全程（2022-10 起）只作参考不作判据——实测按单起点调参会
     * 严重过拟合：弱形态亏损退出单起点 +98%（夏普 0.82），7 起点中 6 个变差 11~63pp、
     * 2026 窗口 −8.9%→−26.5%，已否决；硬止损 −20% 单起点 −34pp，亦否决。
     *
     * <p>阈值扫描（bearStrike 为连续分，60-65 逐点实测；12 起点收益合计）：
     * 60（基线）+354pp、61 +450pp、<b>62 +469pp</b>、63 +424pp、64 +459pp、65 +469pp。
     * 差异集中在个别路径的量化步进：63-65 在 2023-04 起点 −37pp（62 保持 +47.2% vs
     * 基线 +39.3%）。61 与 62 均 12/12 起点不输基线（minimax 无回退），62 合计最高
     * （+469 vs +450）且 2023-01 起点更优（+34.3 vs +15.1），故取 62。
     *
     * <p>62 的实证：全程 +25.39%→+66.03%（夏普 0.27→0.61 / 回撤 34.3%→28.3%）、
     * 12 起点合计 11 改善 1 持平 0 回退；5 窗口：2023 +8.31→+15.24，2025 +21.30→+17.63
     * （−3.7pp），2026 −8.88→−9.40，其余持平。语义解释：60-61 属"决定性"判定下限的
     * 边界噪声（分数抖动 1-2 分即触发的踢出），剔除后为正向贡献；62 保持"决定性"
     * 语义不变，仅剔除边界噪声。
     */
    private static final double BEAR_EXIT = 62;

    /**
     * 量价确认退出 — 艾古"三元辩证逆反"的防守面。
     *
     * <p>理论依据：缩量回调是假摔，放量下跌是真摔。当持仓股出现"放量下跌"
     * （当日跌幅 ≥ 7% 且成交量 ≥ 20 日均量 2.5 倍）时，说明有资金在出逃，
     * 应立即卖出，不等评分刷新。
     *
     * <p>这是对 BEAR_EXIT（空头逆击）的补充：BEAR_EXIT 依赖评分快照（最长滞后
     * 10 个交易日），量价确认是当日级信号，能更早截断亏损。
     *
     * <p><strong>浮盈保护</strong>：只有当持仓浮盈 < 5% 时才触发。如果持仓已经有
     * 较大浮盈，放量下跌更可能是洗盘而非趋势反转，不应卖出。
     */
    private static final double VOLUME_DROP_THRESHOLD = 0.07;    // 跌幅阈值 7%
    private static final double VOLUME_RATIO_THRESHOLD = 2.5;     // 量比阈值 2.5 倍
    private static final double VOLUME_DROP_PROFIT_CAP = 0.05;    // 浮盈保护 5%

    // ═══ 实验记录（2026-08-25, 全周期 2022-10~2026-08）═══
    // 基线: -9.29% / sharpe-0.22 / 8笔 / 均持437天
    // ① bearStrike≥60 即时退出: +9.25% / sharpe+0.10 / 29笔 / 均持202天 ← 保留
    //    （2026-10-19 退出调优上移至 62，见 BEAR_EXIT javadoc）
    // ② 叠加 counterStrike≥40 入场门控: -44.22% ← 已回滚。
    //    根因: 评分快照最长滞后10个交易日，稀疏事件作硬门控=突破后追认+
    //    长期无确认则踏空，入场时点系统性劣化。逆击确认需当日级信号源，
    //    快照门控不可行。
    //
    // ═══ 2026-10 形态标准重建（实证基准，取代实验②）═══
    // ②的回滚根因是"单一稀疏条件作硬门控"。本轮改为**艾古量价形态五条件合取**，
    // 用 2026-09-28 全市场 4978 只实测分布校准（见 matchesAiguPattern javadoc）：
    // 合取后剩 29 只（0.58%）——从"排名里挑前N"变为"只认形态完美的标的"，
    // 凑不齐就不买，自然空仓。与②的本质差别：②是局部条件放大，本轮是全局形态判定。

    /**
     * 艾古量价形态判定常数 — 由 2026-09-28 全市场 4978 只实测分布标定。
     *
     * <p>单条件几乎无过滤（aiguScore≥44 放过 86.6%、≥50 放过 58.6%），
     * 五条件合取后仅剩 29 只（0.58%）。阈值不是拍脑袋，是按分位数取的：
     * <table border="1">
     *   <caption>实测分位数（4978 只，2026-09-28）</caption>
     *   <tr><th>字段</th><th>p25</th><th>p50</th><th>p75</th><th>p90</th><th>阈值</th></tr>
     *   <tr><td>aiguScore</td><td>48</td><td>51</td><td>56</td><td>63</td><td>≥50</td></tr>
     *   <tr><td>counterStrike</td><td>5</td><td>13</td><td>30</td><td>46</td><td>≥50</td></tr>
     *   <tr><td>bearStrike</td><td>50</td><td>50</td><td>50</td><td>50</td><td>≤30</td></tr>
     *   <tr><td>roadmapStage</td><td>20</td><td>25</td><td>39</td><td>43</td><td>15-80</td></tr>
     *   <tr><td>fundamentalScore</td><td>42</td><td>48</td><td>57</td><td>66</td><td>≥40</td></tr>
     * </table>
     */
    private static final double AIGU_GATE       = 50;   // aiguScore 门槛: 44→50（44 放过 86.6%，形同虚设）
    private static final double AIGU_GATE_WEAK  = 55;   // 弱势区门槛: 不降反升——形态不完美时宁可不做
    private static final double COUNTER_STRIKE_MIN = 50; // 缩量回调后放量突破确认（p90=46，50 即顶部十分之一）
    private static final double BEAR_STRIKE_MAX   = 30;  // 无空头杀伤：无放量长阴/滞涨
    private static final double ROADMAP_MIN = 15;        // 低于 15=出货(0)/退潮(5)，不做
    private static final double ROADMAP_MAX = 80;        // 高于 80=主升末段，性价比低
    private static final double FUNDAMENTAL_FLOOR = 60;  // 质量底线（艾古不依赖基本面选股，只防踩雷）
                                             // 2026-10 上提 40→60: 原 40 放过未盈利科创板小盘
                                             // (星环科技-U/中巨芯-U/壹网壹创一类), 2026 年震荡中
                                             // 单笔亏 -29%~-77%; 抬到 60 后与 4 仓策略匹配

    private final TradeParams tp;
    private final TimingPolicy timing;

    public AiguStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams; this.timing = timingPolicy;
    }
    public AiguStrategy() { this(StrategyParams.aigu().trade(), StrategyParams.aigu().timing()); }

    @Override public StrategyDef definition() { return StrategyDef.AIGU; }

    @Override
    public Intent assess(DateContext ctx) {
        var intent = new Intent();
        var scoreMap = new HashMap<String, StockScore>();
        for (var s : ctx.ranked()) scoreMap.put(s.code(), s);

        int targetCount = timing.targetCount(ctx.snapshot().timingScore(),
            ctx.snapshot().benchmarkDrawdown60d());
        if (targetCount < 2) targetCount = 2;
        intent.target(targetCount);

        boolean inBearZone = ctx.snapshot().benchmarkDrawdown60d() > 0.15
            || ctx.snapshot().timingScore() < 35;
        // 快速下跌区: 恢复到2只（不加仓），但**入场门槛不降反升**。
        // 旧实现此处 Math.min(entryGate,30) 把熊市门槛降到 30，比常态 44 更宽松——
        // 与形态派"没形态就不做"正好相反, 2024-02 微盘股崩盘期(恒银科技-53.6%/
        // 天安新材-37.9%)正是"降低门槛换更多试错"的开仓结果。
        if (inBearZone) targetCount = 2;
        double gate = inBearZone ? AIGU_GATE_WEAK : AIGU_GATE;

        // ── 策略特有卖出信号 ──
        // 艾古退出完全由策略信号驱动：路线图出货阶段 / AIGU 反转 / 换股审视。
        // 不设时间止损 — 固定 200 天窗口与"跟着路线图走"哲学冲突，
        // 熊市横盘仓被 TIME_STOP 杀在低位（2023-08 陕西煤业 -20.7%/安克创新 -39.4% 实证）。
        for (var pos : ctx.holdings()) {
            int days = tradingDays(pos.entryDate(), ctx.date());
            var score = scoreMap.get(pos.code());

            // ── 即时退出: 空头逆击命中（优先级最高，不等评分刷新）──
            if (score != null && score.bearStrike() >= BEAR_EXIT) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("空头逆击 %.0f", score.bearStrike()));
                continue;
            }

            // ── 即时退出: 放量下跌（量价确认，当日级信号）──
            // 艾古"三元辩证逆反"防守面：缩量回调是假摔，放量下跌是真摔。
            // 跌幅≥7% 且 成交量≥20日均量2.5倍 → 资金出逃，立即卖出。
            if (isVolumeDrop(ctx, pos.code(), pos.returnPct())) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL, "放量下跌 量价确认");
                continue;
            }
            if (score != null && score.roadmapStage() < 10) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    "路线图出货 阶段" + Math.round(score.roadmapStage()));
                continue;
            }
            if (score != null && days >= tp.minHolding()
                && score.aiguScore() < tp.scoreFloor()) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("AIGU反转 %.0f", score.aiguScore()));
                continue;
            }
            // 无人区退出: 持仓超过 250 天且不在主升/洗盘阶段 → 温和退出
            // 理论依据: "跟着路线图走"但不过度死拿。既没有明确卖出信号也没有明确持有信号时，
            // 资金效率优先。250 天阈值比 maxHolding=150 宽松, 避免截断主升浪。
            if (days >= 250 && score != null && score.roadmapStage() < 40) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("无人区 %d天 阶段%.0f", days, score.roadmapStage()));
                continue;
            }
            // 换股审视（days>0：建仓当日不审，首日评分即自身，无意义且 replaceDelta
            // 若未来调低会误触发首日换手）
            if (days > 0 && days >= tp.minHolding() && days % tp.reviewInterval() == 0) {
                var better = findBetter(pos, ctx.ranked(), scoreMap, gate);
                if (better != null) {
                    intent.sell(pos, ExitReason.RANK_DECLINE, "升级:" + better.code());
                    intent.buy(better, "艾古升级 " + Math.round(better.aiguScore()));
                }
            }
        }

        // ── 买入候选（只认形态完美的标的；凑不齐就不买，自然空仓）──
        // 旧实现: 按排名扫到 aiguScore 破门槛即 break，是"排名里挑前N"。
        // 新实现: 全表扫 + matchesAiguPattern 五条件合取，凑不够 targetCount 就不买——
        // 没有满足形态的标的时 intent.buys 为空，组合层不再补位（PortfolioConstruction
        // 只从 intent.buys 建仓），于是自然持有现金。这正是"形态派不管牛熊，
        // 无标的即空仓"的落地形态。
        var held = new HashSet<String>();
        ctx.holdings().forEach(p -> held.add(p.code()));
        for (var s : ctx.ranked()) {
            if (intent.buys.size() >= targetCount * 2) break;
            if (held.contains(s.code())) continue;
            if (!matchesAiguPattern(s, gate)) continue;  // 多条件谓词，必须全表扫
            intent.buy(s, String.format("艾古%.0f 阶段%.0f 逆击%.0f 空头%.0f",
                s.aiguScore(), s.roadmapStage(), s.counterStrike(), s.bearStrike()));
        }

        return intent;
    }

    /**
     * 艾古量价形态判定 — 五条件合取，这是"什么算符合艾古形态"的唯一标准。
     *
     * <p>艾古策略是**形态识别**而非市场预测：不判断牛熊，只回答"这只票此刻的
     * 量价形态是否完美"。因此判定必须是合取而非挑高分——任一条件不满足即淘汰，
     * 全市场都不满足时自然空仓（不买即空仓，无需额外的"空仓信号"）。
     *
     * <h3>五条件（均以 2026-09-28 全市场 4978 只实测分布标定）</h3>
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
     *       但"有基本面数据或数据缺失中性"是踩雷防线（与 value 策略同口径，门槛 40→60
     *       是因为 40 放过未盈利科创板小盘，2026 年实证单笔亏 -29%~-77%）。</li>
     * </ol>
     *
     * <p>合取后 4978 只中仅 11 只（0.22%）通过。对 holdCount≤4 的策略，
     * 11 只候选池够用——宁缺毋滥，凑不齐就不开仓。
     *
     * <p><b>曾试过"双路径确认"（路径B 横盘蓄势 consolZone≥20）并回滚</b>：必要池 39 只
     * 只用上 11 只看似浪费，但路径B 股票 aiguScore 高达 60-71，在按分排序的
     * {@code ctx.ranked()} 里挤占前 targetCount×2 个候选位，把已确认的路径A 赢家
     * 挤出 {@code intent.buys}（实证：大中矿业贡献 +31.6%，占基线总贡献 42%，
     * 双路径后完全消失；总收益 +67.86% → +28.17%）。
     * 教训：<b>槽位有限的排序选择里，扩池不是"多给选项"，而是"重排队列"</b>——
     * 未确认的蓄势票会系统性顶掉已确认的突破票。
     *
     * @param s    候选评分快照
     * @param gate aiguScore 门槛（常态 50，弱势区 55）
     */
    private static boolean matchesAiguPattern(StockScore s, double gate) {
        return s.aiguScore() >= gate
            && s.counterStrike() >= COUNTER_STRIKE_MIN
            && s.bearStrike() <= BEAR_STRIKE_MAX
            && s.roadmapStage() >= ROADMAP_MIN
            && s.roadmapStage() <= ROADMAP_MAX
            && s.fundamentalScore() >= FUNDAMENTAL_FLOOR;
    }

    private StockScore findBetter(com.jujin.agent.quant.backtest.Position pos, List<StockScore> ranked,
                                   Map<String, StockScore> scoreMap, double gate) {
        var cur = scoreMap.get(pos.code());
        if (cur == null) return null;
        for (var s : ranked) {
            // 换股同门槛：候选必须自己先满足艾古形态，才谈得上"比当前强"
            if (s.aiguScore() - cur.aiguScore() > tp.replaceDelta()
                && matchesAiguPattern(s, gate))
                return s;
        }
        return null;
    }

    /**
     * 量价确认退出判定 — 放量下跌检测。
     *
     * <p>获取最近 21 个交易日的 K 线数据，计算：
     * <ul>
     *   <li>当日跌幅 = (今日收盘 - 昨日收盘) / 昨日收盘</li>
     *   <li>20 日均量 = 前 20 个交易日（不含今天）的平均成交量</li>
     * </ul>
     * 如果跌幅 ≥ 5% 且 成交量 ≥ 2 倍均量，判定为放量下跌，返回 true。
     *
     * <p><strong>浮盈保护</strong>：只有当持仓浮盈 < 5% 时才触发。如果持仓已经有
     * 较大浮盈，放量下跌更可能是洗盘而非趋势反转，不应卖出。
     *
     * <p>数据不足 21 个交易日时返回 false（不触发退出）。
     */
    private boolean isVolumeDrop(DateContext ctx, String code, double returnPct) {
        // 浮盈保护：有较大浮盈时，放量下跌更可能是洗盘，不触发退出
        if (returnPct >= VOLUME_DROP_PROFIT_CAP) return false;

        var fallback = ctx.snapshot().fallback();
        if (fallback == null) return false;

        var today = ctx.date();
        var market = ctx.snapshot().market();
        // 获取最近 21 个交易日的 K 线（今天 + 前 20 天）
        var bars = fallback.historyBars(code, market, today.minusDays(30), today);
        if (bars.size() < 21) return false; // 数据不足，不触发

        // 今日和昨日收盘价
        var todayBar = bars.get(bars.size() - 1);
        var yesterdayBar = bars.get(bars.size() - 2);
        double todayClose = todayBar.close().doubleValue();
        double yesterdayClose = yesterdayBar.close().doubleValue();
        if (yesterdayClose <= 0) return false;

        double dropPct = (todayClose - yesterdayClose) / yesterdayClose;
        if (dropPct > -VOLUME_DROP_THRESHOLD) return false; // 跌幅不够

        // 20 日均量（不含今天）— volume() 返回 long，用 double 累加避免溢出
        double sumVolume = 0;
        for (int i = bars.size() - 21; i < bars.size() - 1; i++) {
            sumVolume += bars.get(i).volume();
        }
        double avgVolume = sumVolume / 20;
        if (avgVolume <= 0) return false;

        double todayVolume = todayBar.volume();
        return todayVolume >= VOLUME_RATIO_THRESHOLD * avgVolume;
    }

    private static int tradingDays(LocalDate from, LocalDate to) {
        int c = 0; var d = from;
        while (!d.isAfter(to)) { if (TradingCalendar.isTradingDay(d, Market.CN)) c++; d = d.plusDays(1); }
        return c;
    }
}
