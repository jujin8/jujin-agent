package com.jujin.agent.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.AiguQuantFactorSource;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.StockFactors;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/**
 * 策略级艾古因子源 — 桥接诊断域（analyst 观察员）与回测域（quant FactorEngine）。
 *
 * <p>把经过两轮回测迭代验证的理论因子（有效放量/量K线结构/逆常性/北斗浪位等）
 * 以"分值 + 极性提示"格式输出给 LLM 观察员；负向因子（空头藏身/动量高潮/
 * 三波透支/空头逆击）显式标注方向，防止 LLM 误读强度语义。
 */
public final class QuantAiguFactorSource implements AiguQuantFactorSource {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(QuantAiguFactorSource.class);

    private final FactorEngine engine;
    private final StockCatalogPort index;

    @Inject
    public QuantAiguFactorSource(FactorEngine engine, StockCatalogPort index) {
        this.engine = engine;
        this.index = index;
    }

    @Override
    public String compute(String code, Market market) {
        // 注：ANOMALY 的基准对齐使用中证500 日历——US/HK 股票交易日错位时
        // 大跌日样本不足，因子优雅降级为中性值（无害）
        try {
            StockIdentity id = index.getIdentity(code);
            if (id == null) return null;
            // ThreadLocal 标志（非全局）——并发诊断互不干扰；仅本地数据源
            engine.setCacheOnly(true);
            StockFactors sf = engine.compute(id, MarketTime.today());
            if (sf == null) return null;
            return format(sf, code);
        } catch (Exception e) {
            LOG.debug("[observer-quant] {} 因子计算失败: {}", code, e.getMessage());
            return null;
        } finally {
            engine.setCacheOnly(false);
        }
    }

    /** 分值 + 一行极性提示。缺因子（K线不足）跳过该行。 */
    private static String format(StockFactors sf, String code) {
        var sb = new StringBuilder();
        line(sb, sf, Factor.EFFECTIVE_VOLUME, "有效放量", "高=放量发生在套牢密集区/低位天量处(歼灭空头); 低=无端放量不怀好意");
        line(sb, sf, Factor.VOLUME_STRUCTURE, "量K线结构", "高=量箱体突破或量势温和抬升(价未动量先动)");
        line(sb, sf, Factor.ANOMALY, "逆常性", "高=该跌不跌/破位收回/缩量抗跌(正无庄逆有庄)");
        line(sb, sf, Factor.WAVE_POSITION, "北斗浪位适配", "40-50=横盘蓄势最优; 85-95=主升末段风险");
        line(sb, sf, Factor.ROADMAP, "路线图阶段", "0出货/20吸筹/40试盘/60洗盘/80主升");
        line(sb, sf, Factor.PATTERN_123, "三波透支", "负向: 高=第三波推进完成度+透支比大(反转前兆)");
        line(sb, sf, Factor.BEAR_STRIKE, "空头逆击", "负向: ≥60=明确买点后放量不涨/长阴(离场信号)");
        line(sb, sf, Factor.COUNTER_STRIKE, "多头逆击", "正向确认: 缩量回调后放量突破阻力位");
        line(sb, sf, Factor.BIDIR_DIVERGE, "双向背离", "高=缩量涨→放量跌→止跌的量价最佳配合");
        line(sb, sf, Factor.SELLER_OVERHANG, "空头藏身处", "负向: 上方套牢+获利+恐慌三重压力重");
        line(sb, sf, Factor.MOMENTUM_CLIMAX, "动量高潮", "负向: 急涨+爆量+加速=消耗性末端");
        line(sb, sf, Factor.ACCUMULATION, "庄影吸筹", "高=缩量窄幅后放量突破的主力痕迹");
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void line(StringBuilder sb, StockFactors sf, Factor f,
                             String label, String hint) {
        if (!sf.has(f)) return;
        sb.append(String.format("%s: %.0f/100 (%s)%n", label, sf.get(f), hint));
    }
}
