package com.jujin.agent.quant.def;

import com.jujin.agent.quant.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * 艾古策略定义 — 纯艾古理论驱动的技术形态策略。
 *
 * <p>核心哲学：源自艾古《艾古理论》三大根本原理——
 * <ul>
 *   <li><b>扩散与收敛</b> — 量价关系的周期性：缩量收敛→放量扩散→再收敛，循环往复</li>
 *   <li><b>一二三法则</b> — 趋势以"三"为周期：三段推进后往往转势，第三波是反转前兆</li>
 *   <li><b>三元辩证逆反</b> — 缩量回调是假摔，放量逆击确认真方向</li>
 * </ul>
 *
 * <p>选股画像：处于路线图有利阶段（吸筹/洗盘/主升），量价关系健康，
 * 有庄影吸筹信号，逆击确认突破。不依赖基本面（仅作质量底线），
 * 纯技术形态+量价行为驱动。
 *
 * <p>典型标的：在缩量洗盘后放量突破关键位的技术形态股。
 * 风险等级：中高。持仓周期：1-3个月。止损严格，趋势破位即走。
 */
public final class AiguStrategyDef {

    private AiguStrategyDef() {}

    public static final String ID = "aigu";
    public static final String LABEL = "艾古型";
    public static final String DESCRIPTION = "艾古理论:形态识别+量价背离+路线图择时";
    public static final int SUGGESTED_DAYS = 60;
    public static final String BENCHMARK = "000905"; // 中证500

    /**
     * 因子权重 — 艾古投资哲学:
     * <ul>
     *   <li>艾古理论核心(46%): ROADMAP路线图 + ACCUMULATION吸筹 +
     *       REVERSAL反转 + PATTERN_123法则 + COUNTER_STRIKE逆击</li>
     *   <li>量价行为(12%): VOL_PRICE_DIV量价背离 + VOLUME量能</li>
     *   <li>技术指标(15%): MACD + RSI + BOLL + KDJ 作方向确认</li>
     *   <li>动量辅助(10%): MOMENTUM动量 + PRICE52W价位</li>
     *   <li>资金+情绪(7%): FLOW资金流 + SENTIMENT情绪</li>
     *   <li>质量底线(5%): TRUE_PROFIT + STABILITY(防踩雷)</li>
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);

        // ══ 艾古理论核心 (55%) ══
        w.put(Factor.WAVE_POSITION, 0.30);   // 北斗七星浪位: 横盘(40-50)和主升(85-95)最有价值
                                            // 2026-10 降权 0.40→0.30: favorability 映射把主升末段(90)压到40-70,
                                            // 与艾古"红5主升=最佳买入"矛盾; 让位给更直接的量价确认因子
        w.put(Factor.CONSOL_ZONE, 0.03);    // 横盘整理: 稀疏事件因子, 作连续权重会拖低多数股票评分
                                            // 2026-10 升权 0.0→0.03: "得横盘者得天下"是艾古核心, 不能完全不用
        w.put(Factor.HORIZON_DIST, 0.08);    // 地平线距离: 红牌区(>50)=牛市环境更有利
        w.put(Factor.ROADMAP, 0.03);         // 路线图快照: 降为辅助(WAVE_POSITION已覆盖)
        w.put(Factor.ACCUMULATION, 0.03);    // 庄影吸筹: 降权(0.06→0.03, 逆常性总纲 ANOMALY 上位)
        w.put(Factor.ANOMALY, 0.05);         // 逆常性: "正无庄逆有庄"(该跌不跌+破位收回+缩量抗跌)
                                            // 同口径(指数基准修复后)实验 +44.74% vs +34.46%(+10pp)
        w.put(Factor.REVERSAL, 0.0);         // 反者道之动: 归零(极值反转已由 WAVE_POSITION/MOMENTUM_CLIMAX 覆盖)
        w.put(Factor.PATTERN_123, 0.03);     // 一二三法则: 降权(7浪定位更直接)
        w.put(Factor.COUNTER_STRIKE, 0.0);  // 多头逆击: 稀疏事件因子, 应作门控而非权重（AiguStrategy 买入门控使用）
        w.put(Factor.BEAR_STRIKE, -0.12);    // 空头逆击/杀伤: 走势良好→放量不涨=卖出信号(负向)
        w.put(Factor.EFFECTIVE_VOLUME, 0.08);// 有效放量: 放量×攻击目标×方向(2026-08 新增,
                                            //  区分"歼灭空头的有效放量"与"无端放量不怀好意")
                                            // 2026-10 升权 0.06→0.08: 艾古核心"有效放量=多头歼灭空头"
        w.put(Factor.VOL_PRICE_DIR, 0.10);   // 量价方向（原 VOL_PRICE_DIV 0.05 合并：强度=|DIR-50|×2）
                                            // 2026-10 升权 0.09→0.10: 九宫格量价形态是艾古理论核心
        w.put(Factor.VOL_UNIFORM, 0.0);      // 量均匀度: 统计口径让位 VOLUME_STRUCTURE 形态口径
        w.put(Factor.VOLUME_STRUCTURE, 0.04);// 量K线结构: 量箱体突破+量势健康("量的K线化")
        w.put(Factor.BIDIR_DIVERGE, 0.06);   // 双向背离: 缩量涨→放量跌→止跌=量价最佳配合
        w.put(Factor.SELLER_OVERHANG, -0.06);// 空头藏身处: 获利+套牢+恐慌三重压力(负向)
        w.put(Factor.MOMENTUM_CLIMAX, -0.08);// 动量高潮: 急涨+爆量+加速→消耗性末端(负向)

        // ══ 量价行为 (5%) ══
        w.put(Factor.VOLUME, 0.0);           // 量能趋势: 并入 EFFECTIVE_VOLUME(放量维度重复)

        // ══ 技术指标 (15%) ══
        w.put(Factor.MACD_DIF, 0.0);         // E1: 技术因子归零 — v5 数据补全后实测负贡献(全周期+55.9%→+15.5%)
        w.put(Factor.RSI, 0.0);              // E1: 技术因子归零
        w.put(Factor.BOLL_PCT_B, 0.0);       // E1: 技术因子归零

        // ══ 动量辅助 (7%) ══
        w.put(Factor.MOMENTUM, 0.17);        // 动量方向: 适度跟随趋势(0.20→0.17 让位 EFFECTIVE_VOLUME)
        w.put(Factor.PRICE52W, 0.04);        // 52周价位（原 ROADMAP_PEAK 0.02 并入：同为高位风险度量）

        // ══ 资金+情绪 (7%) ══

        // ══ 质量底线 + 规模 (8%) ══
        w.put(Factor.TRUE_PROFIT, 0.03);     // 真实盈利: 防踩雷
        w.put(Factor.STABILITY, 0.02);       // 盈利稳定性: 防业绩变脸
        w.put(Factor.REVENUE_SCALE, 0.08);   // 营收规模过滤微盘垃圾股(0.03→0.08 实测两头改善, 0.12 扭曲形态选股)

        // ══ 微负/中性 ══
        w.put(Factor.PE, -0.02);             // 轻度回避高估值
        w.put(Factor.DEBT, -0.08);           // 回避高负债（原 DEBT -0.03 + EQUITY_MULTIPLIER -0.05）

        // ══ 不参与 — 不依赖基本面选股 ══
        w.put(Factor.PB, 0.0);
        w.put(Factor.PS, 0.0);
        w.put(Factor.DIVIDEND, 0.0);
        w.put(Factor.ROE, 0.0);
        w.put(Factor.GROSS_MARGIN, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.EPS_GROWTH, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.CURRENT_RATIO, 0.0);
        w.put(Factor.CASH_QUALITY, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        w.put(Factor.MOMENTUM_ACCEL, 0.0);
        w.put(Factor.BOLL_WIDTH, 0.0);

        return w;
    }
}
