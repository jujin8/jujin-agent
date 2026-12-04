package com.jujin.agent.quant.contract;

import com.jujin.agent.quant.factor.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * 价值型策略定义 — 逆向+大市值+高股息+稳盈利。
 *
 * <p>选股画像: 百亿营收龙头,盈利稳定,分红可靠,估值便宜,不在风口。
 * 典型标的: 中国巨石(建材龙头,159亿营收,PE 18x)。
 *
 * <p>风险等级: 保守(低)。持仓周期: 6-12 个月。不止损,越跌越买。
 */
public final class ValueStrategyDef {

    private ValueStrategyDef() {}

    public static final String ID = "value";
    public static final String LABEL = "价值型";
    public static final String DESCRIPTION = "逆向+大市值+高股息:百亿龙头,等风来";
    public static final int SUGGESTED_DAYS = 120;
    public static final String BENCHMARK = "000905";

    /**
     * 因子权重 — 价值投资哲学:
     * <ul>
     *   <li>规模(25%): 百亿营收是底仓前提
     *   <li>分红+稳定(27%): 等得起的回报
     *   <li>质量(25%): 现金流扎实
     *   <li>估值(28%): 便宜才是硬道理
     *   <li>逆向(16%): 不追涨,捡冷门
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 估值: 越便宜越好 (28%)
        w.put(Factor.PE, -0.18);  // 安全边际强化(适度, 避免过度惩罚压缩选股池)
        w.put(Factor.PB, -0.09);
        w.put(Factor.PS, -0.05);
        // 分红+稳定: 价值投资的核心回报 (30%)
        w.put(Factor.DIVIDEND, 0.18);  // 价值回归的股息支撑
        w.put(Factor.STABILITY, 0.15);
        // 规模: 百亿营收才是价值底仓 (32%，原 ASSET_SCALE 0.12 合并)
        w.put(Factor.REVENUE_SCALE, 0.30);  // 规模恢复：百亿龙头是价值底仓前提(稳定+可等待)
        // 质量: 现金流扎实,不过度高杠杆 (25%，杠杆并入 DEBT)
        w.put(Factor.TRUE_PROFIT, 0.18);
        w.put(Factor.CASH_QUALITY, 0.10);
        w.put(Factor.DEBT, -0.13);        // 原 DEBT -0.03 + EQUITY_MULTIPLIER -0.10
        // 逆向: 不追涨, 等转势确认 (22%, 艾古反转因子增强)
        w.put(Factor.MOMENTUM, -0.06);         // 不追涨
        w.put(Factor.PRICE52W, -0.04);         // 不在高位
        w.put(Factor.COUNTER_STRIKE, 0.0); // 🆕 已改为assess()门控    // 🆕 多头逆击: 空头耗尽+多头兜住=转势确认
        w.put(Factor.BIDIR_DIVERGE, 0.0); // 🆕 已改为assess()门控     // 🆕 双向背离: 缩量涨→放量跌→止跌=底部验证
        w.put(Factor.CONSOL_ZONE, 0.0); // 🆕 已改为assess()门控       // 🆕 横盘整理: 价值建仓黄金窗口
        w.put(Factor.WAVE_POSITION, 0.0); // 🆕 已改为assess()门控     // 🆕 买入适配: 避开下跌区
        w.put(Factor.BEAR_STRIKE, 0.0); // 🆕 已改为assess()门控      // 🆕 空头杀伤: 不接飞刀
        w.put(Factor.SELLER_OVERHANG, 0.0); // 🆕 已改为assess()门控  // 🆕 套牢压力: 上方阻力回避
        // 板块加速度: 冷转暖时进场 (10%)
        // 技术辅助
        w.put(Factor.ACCUMULATION, 0.08);      // 庄影吸筹
        w.put(Factor.REVERSAL, 0.08);          // 反者道之动（原 VOL_PRICE_DIV 0.05 并入：背离强度=均值回归机会）
        // 辅助
        w.put(Factor.ROE, 0.08);  // 盈利质量
        w.put(Factor.CURRENT_RATIO, 0.03);
        w.put(Factor.ROADMAP, -0.05);         // 保留: 价值策略仍需路线图快照辅助
        w.put(Factor.EPS_GROWTH, 0.03);   // 原 SECTOR_EARNINGS（同源）合并
        // 新因子置零(已通过 COUNTER_STRIKE 等覆盖)
        w.put(Factor.PATTERN_123, 0.0);
        w.put(Factor.VOL_PRICE_DIR, 0.0);
        w.put(Factor.VOL_UNIFORM, 0.0);
        w.put(Factor.HORIZON_DIST, 0.0);
        w.put(Factor.MOMENTUM_CLIMAX, 0.0);
        // 不参与
        w.put(Factor.VOLUME, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.GROWTH_ACCEL, 0.03);  // 增速改善: 降扰动
        w.put(Factor.GROSS_MARGIN, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);

        // ── 逐日采集新因子（2026-10-16 接入，权重 0 = 待数据积累）──
        // 一致预期历史始于 2026-10-09、两融始于 2026-08-13、估值分位可回溯至 2024-09；
        // 回测窗口内大部分日期无值，评分按中性 50 计入分母（稀释），故先置 0。
        // 数据覆盖 ≥95% 回测窗口后，用 backtest 对比定权（见 docs/strategy-design.md）。
        w.put(Factor.PE_PCTL, 0.0);           // PE 历史分位
        w.put(Factor.MARGIN_BAL_RATIO, 0.0);  // 两融拥挤度
        w.put(Factor.MARGIN_NET_BUY, 0.0);    // 融资净买入
        return w;
    }
}
