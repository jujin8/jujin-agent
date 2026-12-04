package com.jujin.agent.quant.contract;

import com.jujin.agent.quant.factor.Factor;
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
        w.put(Factor.EPS_GROWTH, 0.07);
        // 核心: 趋势强度 (38%) — alpha主来源（含原 MOMENTUM_CONFIRMED 0.09）
        // 2026-08 校准: MOMENTUM → REL_MOMENTUM (个股−市场相对强度, 消除绝对动量虚高与逆势追高)
        // 2026-08 校准: 已切换 REL_MOMENTUM（个股−市场相对强度）为唯一动量因子
        w.put(Factor.REL_MOMENTUM, 0.0);   // 权重 0 = 对照实验暂不启用（历史超基准依赖市场项，缺失时语义不稳）
        w.put(Factor.MOMENTUM, 0.28);
        w.put(Factor.PRICE52W, 0.10);
        w.put(Factor.MOMENTUM_ACCEL, 0.05);
        // 🆕 打板情绪: 短线辅助增强 (10% — 仅LIMIT_UP_HEAT有个股区分度, 其余转为条件缩放)
        // 技术指标 (15%)
        w.put(Factor.MACD_DIF, 0.0);      // v5 技术数据补全后实测负贡献(全周期+48.6%→-14.8%), 归零
        w.put(Factor.RSI, 0.0);           // v5 归零
        w.put(Factor.BOLL_PCT_B, 0.0);    // v5 归零
        // 情绪+资金 (12% — IC审计提示SENT/VOL 20日IC为负, 但清权回测恶化(-16%), 保持原权重)
        w.put(Factor.VOLUME, 0.07);  // 热点放量确认
        w.put(Factor.MOMENTUM_CLIMAX, -0.06);  // 避开动量高潮末端（降回撤）
        // 量价背离不参与 — 动量策略不判断衰竭, 那是艾古的事
        // 不参与 — 去掉小市值偏好,让趋势本身说话
        w.put(Factor.REVENUE_SCALE, -0.08);  // 偏好小盘股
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
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.0);
        w.put(Factor.ROADMAP, 0.0);
        w.put(Factor.BOLL_WIDTH, 0.0);

        // ── 逐日采集新因子（2026-10-16 接入，权重 0 = 待数据积累）──
        // 一致预期历史始于 2026-10-09、两融始于 2026-08-13、估值分位可回溯至 2024-09；
        // 回测窗口内大部分日期无值，评分按中性 50 计入分母（稀释），故先置 0。
        // 数据覆盖 ≥95% 回测窗口后，用 backtest 对比定权（见 docs/strategy-design.md）。
        w.put(Factor.MARGIN_NET_BUY, 0.0);    // 融资净买入(杠杆资金)
        w.put(Factor.EXPECT_REVISION, 0.0);   // 一致预期上修
        return w;
    }
}
