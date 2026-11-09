package com.jujin.agent.quant.contract;

import com.jujin.agent.quant.factor.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * GARP 策略定义 — 以合理价格买成长,增长与估值平衡。
 *
 * <p>选股画像: 高成长+中等估值+行业景气。盈利增速和营收增速是核心驱动力,
 * 同时要求估值不离谱。典型标的: 中际旭创(光模块龙头,利润+138%,PE合理),
 * 鹏辉能源(新能源,营收+49%,利润反转)。
 *
 * <p>风险等级: 平衡(中)。持仓周期: 2-4 个月。月度审视,止盈+30%。
 */
public final class GarpStrategyDef {

    private GarpStrategyDef() {}

    public static final String ID = "garp";
    public static final String LABEL = "GARP";
    public static final String DESCRIPTION = "以合理价格买成长:增长与估值平衡";
    public static final int SUGGESTED_DAYS = 80;
    public static final String BENCHMARK = "000906";

    /**
     * 因子权重 — GARP 投资哲学:
     * <ul>
     *   <li>成长(22%): EPS增速+营收增速,适度降权减少季报噪音
     *   <li>质量(25%): ROE+盈利稳定性,GARP要有质量底
     *   <li>估值(20%): 提权,PE/PB不贵才是"合理价格"
     *   <li>动量+行业(15%): 降低热度/情绪依赖
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 成长: 降权减少季报噪音 (30%→26%，含原 SECTOR_EARNINGS 0.06 合并)
        w.put(Factor.EPS_GROWTH, 0.20);  // 14→20：合并原 SECTOR_EARNINGS 权重（底层同源 netProfitYoy）
        w.put(Factor.REV_GROWTH, 0.06);  // 行业景气
        w.put(Factor.GROWTH_ACCEL, 0.05);  // 增速改善(反转信号): 0.10→0.05 降扰动
        // 质量: 提STABILITY过滤盈利波动 (28%→25%)
        w.put(Factor.ROE, 0.03);
        w.put(Factor.TRUE_PROFIT, 0.07);
        w.put(Factor.GROSS_MARGIN, 0.04);
        w.put(Factor.NET_MARGIN, 0.04);
        w.put(Factor.STABILITY, 0.06);       // 3→6: 核心提升
        w.put(Factor.CURRENT_RATIO, 0.02);
        w.put(Factor.DEBT, -0.07);            // 原 DEBT -0.02 + EQUITY_MULTIPLIER -0.05
        w.put(Factor.DIVIDEND, 0.05);         // 3→5
        // 估值: 提权 (15%→20%) — 合成 PEG 成为 GARP 核心估值约束
        w.put(Factor.PE, 0.0);
        w.put(Factor.PB, -0.08);              // -6→-8
        w.put(Factor.PS, -0.04);              // -3→-4
        w.put(Factor.PEG, -0.10);             // 合成 PEG: 温和负向约束(过度强化会误杀高成长股)
        // 动量: 适度保留 (13%→10%)
        w.put(Factor.MOMENTUM, 0.10);  // 恢复趋势确认
        w.put(Factor.PRICE52W, 0.04);
        w.put(Factor.VOLUME, 0.02);
        // 行业+情绪+资金: 降低热度 (13%→5%)
        // 艾古理论
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.06);
        w.put(Factor.ROADMAP, 0.10);  // 路线图择时辅助(恢复)
        // 规模（原 ASSET_SCALE 0.03 合并）
        w.put(Factor.REVENUE_SCALE, 0.08);
        // 其他质量
        w.put(Factor.CASH_QUALITY, 0.03);
        w.put(Factor.ASSET_TURNOVER, 0.0);

        // ── 逐日采集新因子（2026-10-16 接入，权重 0 = 待数据积累）──
        // 一致预期历史始于 2026-10-09、两融始于 2026-08-13、估值分位可回溯至 2024-09；
        // 回测窗口内大部分日期无值，评分按中性 50 计入分母（稀释），故先置 0。
        // 数据覆盖 ≥95% 回测窗口后，用 backtest 对比定权（见 docs/strategy-design.md）。
        w.put(Factor.EXPECT_PEG, 0.0);        // 预期PEG(越高越贵)
        w.put(Factor.EXPECT_REVISION, 0.0);   // 一致预期上修
        w.put(Factor.PE_PCTL, 0.0);           // PE 历史分位
        return w;
    }
}
