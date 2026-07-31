package com.jujin.agent.strategy.def;

import com.jujin.agent.strategy.Factor;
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

    public static final double[] WEIGHTS_4D = {0.50, 0.10, 0.20, 0.20};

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
        w.put(Factor.WAVE_POSITION, 0.40);   // 北斗七星浪位: 横盘(40-50)和主升(85-95)最有价值
        w.put(Factor.CONSOL_ZONE, 0.0);     // 横盘整理: 艾古最看重, 得横盘者得天下
        w.put(Factor.HORIZON_DIST, 0.08);    // 地平线距离: 红牌区(>50)=牛市环境更有利
        w.put(Factor.ROADMAP, 0.03);         // 路线图快照: 降为辅助(WAVE_POSITION已覆盖)
        w.put(Factor.ROADMAP_PEAK, 0.02);    // 路线图峰值: 降为辅助
        w.put(Factor.ACCUMULATION, 0.06);    // 庄影吸筹: 主力资金痕迹(已加充分下跌前置)
        w.put(Factor.REVERSAL, 0.02);        // 反者道之动: 降权(WAVE_POSITION已含底部判断)
        w.put(Factor.PATTERN_123, 0.03);     // 一二三法则: 降权(7浪定位更直接)
        w.put(Factor.COUNTER_STRIKE, 0.0);  // 多头逆击: 空头正盛→多头兜住抛压放量突破
        w.put(Factor.BEAR_STRIKE, -0.12);    // 空头逆击/杀伤: 走势良好→放量不涨=卖出信号(负向)
        w.put(Factor.VOL_PRICE_DIR, 0.04);   // 量价方向: 价涨量缩=健康, 价跌量增=危险
        w.put(Factor.VOL_UNIFORM, 0.04);     // 量均匀度: 匀速匀量=无死地(健康)
        w.put(Factor.BIDIR_DIVERGE, 0.06);   // 双向背离: 缩量涨→放量跌→止跌=量价最佳配合
        w.put(Factor.SELLER_OVERHANG, -0.06);// 空头藏身处: 获利+套牢+恐慌三重压力(负向)
        w.put(Factor.MOMENTUM_CLIMAX, -0.08);// 动量高潮: 急涨+爆量+加速→消耗性末端(负向)

        // ══ 量价行为 (8%) ══
        w.put(Factor.VOL_PRICE_DIV, 0.05);   // 量价背离强度: 辅助验证
        w.put(Factor.VOLUME, 0.03);          // 量能趋势: 放量=活跃, 资金参与度

        // ══ 技术指标 (15%) ══
        w.put(Factor.MACD_DIF, 0.05);        // MACD 方向确认
        w.put(Factor.RSI, 0.04);             // RSI 超买超卖
        w.put(Factor.BOLL_PCT_B, 0.03);      // 布林带位置
        w.put(Factor.KDJ_K, 0.03);           // KDJ 短期动能

        // ══ 动量辅助 (10%) ══
        w.put(Factor.MOMENTUM, 0.20);        // 动量方向: 适度跟随趋势
        w.put(Factor.PRICE52W, 0.02);        // 52周价位: 不在极高位置接盘

        // ══ 资金+情绪 (7%) ══
        w.put(Factor.FLOW, 0.04);            // 主力资金流: 辅助验证
        w.put(Factor.SENTIMENT, 0.03);       // 新闻情绪: 辅助参考

        // ══ 质量底线 + 规模 (8%) ══
        w.put(Factor.TRUE_PROFIT, 0.03);     // 真实盈利: 防踩雷
        w.put(Factor.STABILITY, 0.02);       // 盈利稳定性: 防业绩变脸
        w.put(Factor.REVENUE_SCALE, 0.03);   // 🆕 营收规模: 过滤微盘股(波动大)

        // ══ 微负/中性 ══
        w.put(Factor.PE, -0.02);             // 轻度回避高估值
        w.put(Factor.DEBT, -0.03);           // 回避高负债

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
        w.put(Factor.SECTOR_HEAT, 0.0);
        w.put(Factor.SECTOR_EARNINGS, 0.0);
        w.put(Factor.REVENUE_SCALE, 0.0);
        w.put(Factor.ASSET_SCALE, 0.0);
        w.put(Factor.CASH_QUALITY, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        w.put(Factor.EQUITY_MULTIPLIER, 0.0);
        w.put(Factor.ROA, 0.0);
        w.put(Factor.MOMENTUM_CONFIRMED, 0.0);
        w.put(Factor.MOMENTUM_ACCEL, 0.0);
        w.put(Factor.MOMENTUM_LEADERSHIP, 0.0);
        w.put(Factor.SECTOR_RS_ACCEL, 0.0);
        w.put(Factor.LIMIT_UP_HEAT, 0.0);
        w.put(Factor.BREAK_RATE_FEAR, 0.0);
        w.put(Factor.BOARD_HEIGHT, 0.0);
        w.put(Factor.THEME_ALIGNMENT, 0.0);
        w.put(Factor.MOMENTUM_MOOD_ADJUSTED, 0.0);
        w.put(Factor.MACD200_DIF, 0.0);
        w.put(Factor.KDJ_D, 0.0);
        w.put(Factor.BOLL_WIDTH, 0.0);

        return w;
    }
}
