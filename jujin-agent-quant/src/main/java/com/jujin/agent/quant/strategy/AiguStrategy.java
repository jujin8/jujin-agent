package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyParams.TradeParams;
import com.jujin.agent.quant.contract.StrategyParams.TimingPolicy;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;
import com.jujin.agent.quant.factor.AiguAnalyzer;
import com.jujin.agent.quant.factor.AiguAssessment;
import com.jujin.agent.quant.factor.AiguR1Policy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.Intent;
import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.contract.TradingStrategy;

public final class AiguStrategy implements TradingStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(AiguStrategy.class);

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
    // ═══ 2026-10-20 语义审计：本策略的实际打法 = 强势股回调续涨 ═══
    // 买入门控（见 AiguPattern）测的是"突破+放量"，"阴出"(回调) 只是可选加分项，
    // 且路线图门控放行高位洗盘/主升 —— 与"长期横盘→阴出→阳现"的基座反转不是一回事。
    // 行为不改（基线 +66.03% 有效），但别按基座反转的纪律要求它。详见 CHANGELOG
    // 2026-10-20「aigu 语义审计与正名」节与 AiguPattern 类 javadoc 的"语义边界"。

    // ═══ 2026-10 形态标准重建（实证基准，取代实验②）═══
    // ②的回滚根因是"单一稀疏条件作硬门控"。本轮改为**艾古量价形态五条件合取**，
    // 用 2026-09-28 全市场 4978 只实测分布校准（见 AiguPattern javadoc）：
    // 合取后剩 29 只（0.58%）——从"排名里挑前N"变为"只认形态完美的标的"，
    // 凑不齐就不买，自然空仓。与②的本质差别：②是局部条件放大，本轮是全局形态判定。
    // 曾试过"双路径确认"（路径B 横盘蓄势 consolZone≥20）并回滚：必要池 39 只
    // 只用上 11 只看似浪费，但路径B 股票 aiguScore 高达 60-71，在按分排序的
    // ctx.ranked() 里挤占前 targetCount×2 个候选位，把已确认的路径A 赢家
    // 挤出 intent.buys（实证：大中矿业贡献 +31.6%，占基线总贡献 42%，
    // 双路径后完全消失；总收益 +67.86% → +28.17%）。
    // 教训：槽位有限的排序选择里，扩池不是"多给选项"，而是"重排队列"——
    // 未确认的蓄势票会系统性顶掉已确认的突破票。

    // 艾古形态阈值与判定已抽到 AiguPattern（com.jujin.agent.quant）——
    // 选股（/api/selection/aigu）与回测共用同一事实源，避免"回测认的形态"与
    // "选股给的名单"两套口径漂移。阈值标定（2026-09-28 全市场 4978 只实测分位数）
    // 见该类 javadoc。

    /** Phase 2 否决项组合：单项消融 + 2/3 与 3/3 集体确认。 */
    public enum VetoMode {
        OFF, R1, INTRADAY, SUPPLY,
        /** 任一条件成立即否决（旧的全开语义）。 */
        ALL,
        /** 三项中至少两项成立才否决。 */
        MAJORITY,
        /** 三项全部成立才否决。 */
        ALL3;

        static VetoMode parse(String raw) {
            if (raw == null) return OFF;
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "r1" -> R1;
                case "intraday", "shadow", "upper_shadow" -> INTRADAY;
                case "supply" -> SUPPLY;
                case "all", "any" -> ALL;
                case "2of3", "majority", "two_of_three" -> MAJORITY;
                case "3of3", "all3", "three_of_three" -> ALL3;
                default -> OFF;
            };
        }
    }

    /** 实验模式文件：每轮回测构造策略时读取，改文件即可切换，无需重启。 */
    private static final String VETO_MODE_FILE_PROP = "jujin.aigu.veto.modeFile";
    private static final String VETO_MODE_PROP = "jujin.aigu.veto.mode";
    /** 实验 B：入场结构低点硬止损，默认关闭。 */
    private static final String STOP_LOSS_PROP = "jujin.aigu.stoploss";
    private static final double STOP_LOSS_BUFFER = 0.01;
    /**
     * R1 选股端：R1 + 供给/长上影 → 禁止新买；默认关闭。
     *
     * <p><b>退出端不做任何 R1 动作</b>（2026-11-26 B 决策）。两窗口归因显示
     * R1 退出（清仓/减半）的净效果被组合路径主导：旧版完整 R1 在 2022 赢
     * 33pp、2024 输 14.8pp；融合版反过来（2022 输 26pp、2024 赢 5.6pp）。
     * 两版都没有通过 minimax，因此 R1 只保留选股端的 NO_BUY，卖出完全交给
     * 既有的移动止盈 / 阶梯止盈 / 空头逆击 / 放量下跌 / 路线图 / AIGU 反转。
     *
     * <p><b>选股端单独回测（2026-11-26）也没有通过：</b>2022 窗口 +2.00%
     * （基线 +11.00%，-9.0pp），2024 窗口 +15.72%（与基线逐笔一致）。
     * 2022 的回退来自 2025-07-30：R1+供给/长上影 拦下光线传媒后，买入循环
     * 顺延补入天士力（跑输基准 36pp），占住槽位 13 个月，错过达利凯普
     * （同期超额 +33pp）。被拦候选 60 日超额中位：2022 -0.7%、2024 -3.9%，
     * 信号方向不差，但补位与槽位路径决定结果。开关因此保持默认关闭。
     */
    private static final String R1_BUY_PROP = "jujin.aigu.r1buy";

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final VetoMode vetoMode;
    private final boolean stopLossEnabled = Boolean.getBoolean(STOP_LOSS_PROP);
    private final boolean r1BuyEnabled = Boolean.getBoolean(R1_BUY_PROP);

    public AiguStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                        boolean vetoEnabled) {
        this(tradeParams, timingPolicy,
            vetoEnabled ? VetoMode.ALL : VetoMode.OFF);
    }

    AiguStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                 VetoMode vetoMode) {
        this.tp = tradeParams; this.timing = timingPolicy;
        this.vetoMode = vetoMode == null ? VetoMode.OFF : vetoMode;
    }

    public AiguStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this(tradeParams, timingPolicy, configuredVetoMode());
    }

    public AiguStrategy() {
        this(StrategyParams.aigu().trade(), StrategyParams.aigu().timing(),
            configuredVetoMode());
    }

    /**
     * 否决模式来源：实验文件 > 系统属性 > 旧布尔开关。
     * 默认 OFF；文件不存在/内容非法也回落 OFF，绝不影响生产默认行为。
     */
    private static VetoMode configuredVetoMode() {
        String file = System.getProperty(VETO_MODE_FILE_PROP, "");
        if (!file.isBlank()) {
            try {
                return VetoMode.parse(Files.readString(Path.of(file)));
            } catch (Exception ignored) {
                return VetoMode.OFF;
            }
        }
        String mode = System.getProperty(VETO_MODE_PROP, "");
        if (!mode.isBlank()) return VetoMode.parse(mode);
        return Boolean.getBoolean("jujin.aigu.veto") ? VetoMode.ALL : VetoMode.OFF;
    }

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

        boolean inBearZone = AiguPattern.weakZone(
            ctx.snapshot().benchmarkDrawdown60d(), ctx.snapshot().timingScore());
        // 快速下跌区: 恢复到2只（不加仓），但**入场门槛不降反升**。
        // 旧实现此处 Math.min(entryGate,30) 把熊市门槛降到 30，比常态 44 更宽松——
        // 与形态派"没形态就不做"正好相反, 2024-02 微盘股崩盘期(恒银科技-53.6%/
        // 天安新材-37.9%)正是"降低门槛换更多试错"的开仓结果。
        if (inBearZone) targetCount = 2;
        double gate = AiguPattern.gate(inBearZone);

        // ── 策略特有卖出信号 ──
        // 艾古退出完全由策略信号驱动：路线图出货阶段 / AIGU 反转。
        // 不设时间止损 — 固定 200 天窗口与"跟着路线图走"哲学冲突，
        // 熊市横盘仓被 TIME_STOP 杀在低位（2023-08 陕西煤业 -20.7%/安克创新 -39.4% 实证）。
        for (var pos : ctx.holdings()) {
            int days = TradingCalendar.tradingDaysBetween(pos.entryDate(), ctx.date());
            var score = scoreMap.get(pos.code());

            // 实验 B：跌破入场结构低点 → 硬止损；默认关闭。
            if (stopLossEnabled) {
                double entryLow = entryStructureLow(ctx, pos);
                if (Double.isFinite(entryLow)
                    && pos.currentPrice() <= entryLow * (1 - STOP_LOSS_BUFFER)) {
                    intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                        String.format("结构止损：现价%.2f 跌破入场结构低点%.2f",
                            pos.currentPrice(), entryLow));
                    continue;
                }
            }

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
            if (score != null && days >= tp.minHoldingDays()
                && score.aiguScore() < tp.scoreFloor()) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("AIGU反转 %.0f", score.aiguScore()));
                continue;
            }
            // 无人区退出: 持仓超过 250 天且不在主升/洗盘阶段 → 温和退出
            // 理论依据: "跟着路线图走"但不过度死拿。既没有明确卖出信号也没有明确持有信号时，
            // 资金效率优先。250 天阈值比 maxHoldingDays=150 宽松, 避免截断主升浪。
            if (days >= 250 && score != null && score.roadmapStage() < 40) {
                intent.sell(pos, ExitReason.SIGNAL_REVERSAL,
                    String.format("无人区 %d天 阶段%.0f", days, score.roadmapStage()));
                continue;
            }
            // 换股审视通道 2026-10-19 移除：replaceDelta=50 的评分差实际不可达，
            // reviewInterval 60/30/90 回测逐位一致——留着只是死代码。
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
            if (!AiguPattern.matches(s, gate)) continue;  // 多条件谓词，必须全表扫
            if (r1BuyEnabled) {
                // R1 只做选股端：单独 WARN 不硬禁买；R1 + 供给/长上影才 NO_BUY。
                var a = aiguAssessment(ctx, s.code());
                var d = AiguR1Policy.screen(a);
                if (d.blockBuy()) {
                    // 归因用：记录被拦下的候选（只影响日志，不影响行为）。
                    LOG.info("R1_NOBUY {} {} {} {}", ctx.date(), s.code(), s.name(), d.reason());
                    continue;
                }
            } else if (vetoed(ctx, s.code())) {
                continue;
            }
            intent.buy(s, String.format("艾古%.0f 阶段%.0f 逆击%.0f 空头%.0f",
                s.aiguScore(), s.roadmapStage(), s.counterStrike(), s.bearStrike()));
        }

        return intent;
    }

    /**
     * Phase 2 否决：只对已经通过五条件的买入候选做减法，不改卖出/门控。
     * 用日线代理检查 R1、长上影/收盘低位/假突破、上方供给。
     * 模式可拆分，便于逐项 A/B 定位回退来源。
     */
    private boolean vetoed(DateContext ctx, String code) {
        if (vetoMode == VetoMode.OFF) return false;
        var a = aiguAssessment(ctx, code);
        if (a == null) return false;
        var s = a.signals();
        boolean r1 = s.r1BearishCongestion().active();
        boolean intraday = s.intradayVeto().active();
        boolean supply = s.supplyVeto().active();
        int hits = (r1 ? 1 : 0) + (intraday ? 1 : 0) + (supply ? 1 : 0);
        return switch (vetoMode) {
            case R1 -> r1;
            case INTRADAY -> intraday;
            case SUPPLY -> supply;
            case ALL -> hits >= 1;
            case MAJORITY -> hits >= 2;
            case ALL3 -> hits == 3;
            case OFF -> false;
        };
    }

    /**
     * 入场结构低点：入场日及之前 2 根 K 线的最低 low。
     *
     * <p>不保存 entry channel，也不做未来数据；只用 entryDate 当日及之前的数据。
     * 找不到入场附近 K 线时返回 NaN，不触发止损。
     */
    private double entryStructureLow(DateContext ctx, Position pos) {
        var fallback = ctx.snapshot().fallback();
        if (fallback == null) return Double.NaN;
        var bars = fallback.historyBars(pos.code(), ctx.snapshot().market(),
            pos.entryDate().minusDays(10), pos.entryDate());
        if (bars == null || bars.isEmpty()) return Double.NaN;
        double low = Double.POSITIVE_INFINITY;
        int taken = 0;
        for (int i = bars.size() - 1; i >= 0 && taken < 3; i--) {
            var b = bars.get(i);
            if (b.date().isAfter(pos.entryDate())) continue;
            low = Math.min(low, b.low().doubleValue());
            taken++;
        }
        return taken == 0 ? Double.NaN : low;
    }

    /** 读持仓股票截至当日的艾古评估；数据不足/无 fallback 返回 null。 */
    private AiguAssessment aiguAssessment(DateContext ctx, String code) {
        var fallback = ctx.snapshot().fallback();
        if (fallback == null) return null;
        var bars = fallback.historyBars(code, ctx.snapshot().market(),
            ctx.date().minusDays(500), ctx.date());
        if (bars == null || bars.size() < 60) return null;
        return AiguAnalyzer.analyze(bars, -1);
    }

    /**
     * 量价确认退出判定 — 放量下跌检测。
     *
     * <p>获取最近 21 个交易日的 K 线数据，计算：
     * <ul>
     *   <li>当日跌幅 = (今日收盘 - 昨日收盘) / 昨日收盘</li>
     *   <li>20 日均量 = 前 20 个交易日（不含今天）的平均成交量</li>
     * </ul>
     * 如果跌幅 ≥ 7% 且 成交量 ≥ 2.5 倍均量，判定为放量下跌，返回 true。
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
}
