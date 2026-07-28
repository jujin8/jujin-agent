package com.jujin.agent.strategy.def;

import com.jujin.agent.strategy.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * 动量策略定义 — 趋势跟随+热点追逐+去弱留强。
 *
 * <p>选股画像: 强势趋势,热门板块,放量突破。偏小市值(弹性大),
 * 不关心估值和基本面,纯价格行为+情绪+资金驱动。
 *
 * <p>风险等级: 激进(高)。持仓周期: 天到周。严格止损,快速轮换。
 */
public final class MomentumStrategyDef {

    private MomentumStrategyDef() {}

    public static final String ID = "momentum";
    public static final String LABEL = "动量型";
    public static final String DESCRIPTION = "趋势跟随+热点追逐+去弱留强:偏小市值弹性";
    public static final int SUGGESTED_DAYS = 40;
    public static final String BENCHMARK = "399006"; // 创业板指

    public static final double[] WEIGHTS_4D = {0.28, 0.20, 0.32, 0.20};

    /**
     * 因子权重 — 趋势跟随哲学:
     * <ul>
     *   <li>板块风口(25%): 热板块+领涨股=动量核心
     *   <li>趋势强度(38%): 价格趋势确认 — 方向对+量确认，核心alpha来源
     *   <li>打板情绪(10%): 🆕 短线辅助 — 涨停强度全市场信号，低权重增强
     *   <li>技术指标(15%): MACD+RSI+KDJ — 纯价格信号强化
     *   <li>情绪+资金(12%): 众人拾柴 — 辅助验证
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 板块风口 (25%)
        w.put(Factor.SECTOR_HEAT, 0.10);
        w.put(Factor.MOMENTUM_LEADERSHIP, 0.08);
        w.put(Factor.SECTOR_EARNINGS, 0.07);
        // 核心: 趋势强度 (38%) — alpha主来源
        w.put(Factor.MOMENTUM, 0.18);
        w.put(Factor.PRICE52W, 0.10);
        w.put(Factor.MOMENTUM_CONFIRMED, 0.09);
        w.put(Factor.MOMENTUM_ACCEL, 0.05);
        // 🆕 打板情绪: 短线辅助增强 (10% — 仅LIMIT_UP_HEAT有个股区分度, 其余转为条件缩放)
        w.put(Factor.LIMIT_UP_HEAT, 0.04);       // 唯一有个股区分度的打板因子
        w.put(Factor.THEME_ALIGNMENT, 0.02);     // 题材匹配精度有限, 仅辅助
        w.put(Factor.MOMENTUM_MOOD_ADJUSTED, 0.04); // 🆕 动量×打板情绪缩放(仅极端信号介入)
        // 技术指标 (15%)
        w.put(Factor.MACD_DIF, 0.05);
        w.put(Factor.RSI, 0.05);
        w.put(Factor.KDJ_K, 0.03);
        w.put(Factor.BOLL_PCT_B, 0.02);
        // 情绪+资金 (12%)
        w.put(Factor.SENTIMENT, 0.05);
        w.put(Factor.FLOW, 0.04);
        w.put(Factor.VOLUME, 0.03);
        // 量价背离(负相关:背离=风险) (5%)
        w.put(Factor.VOL_PRICE_DIV, -0.05);
        // 不参与 — 去掉小市值偏好,让趋势本身说话
        w.put(Factor.REVENUE_SCALE, 0.0);
        w.put(Factor.ASSET_SCALE, 0.0);
        // 不参与
        w.put(Factor.PE, 0.0);
        w.put(Factor.PB, 0.0);
        w.put(Factor.PS, 0.0);
        w.put(Factor.DIVIDEND, 0.0);
        w.put(Factor.ROE, 0.0);
        w.put(Factor.GROSS_MARGIN, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.STABILITY, 0.0);
        w.put(Factor.CURRENT_RATIO, 0.0);
        w.put(Factor.DEBT, 0.0);
        w.put(Factor.EPS_GROWTH, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.SECTOR_RS_ACCEL, 0.0);
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.0);
        w.put(Factor.ROADMAP, 0.0);
        w.put(Factor.KDJ_D, 0.0);
        w.put(Factor.BOLL_WIDTH, 0.0);
        return w;
    }
}
