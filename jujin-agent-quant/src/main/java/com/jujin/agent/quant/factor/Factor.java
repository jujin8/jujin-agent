package com.jujin.agent.quant.factor;

import static com.jujin.agent.quant.factor.FactorMath.*;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.ConsensusPort;

/**
 * 客观因子枚举 — 单一事实源,三种投资哲学共享、各自带符号读取。
 *
 * <p><strong>PC 合规性</strong>：本枚举全部值均通过 {@link FactorEngine} 从
 * 原始 K 线 + 基本面计算得出，是纯数学变换，不依赖策略权重/截面排名/组合状态。
 * 新增枚举值时请确保它只依赖 {@code bars} / {@code fundLines} 或现有 cache，
 * 不要引入策略层概念（如策略加权分、择时持仓比例、截面分位数等）。
 *
 * <p>每个因子都被 {@link FactorEngine} 归一化为 0-100 的"强度"(intensity):
 * 强度越高 = 该因子本身越显著(如 PE 强度高=越贵、动量强度高=涨势越强、
 * ROE 强度高=盈利越强)。因子的"好/坏"完全由哲学在读取时通过符号决定,
 * 因子本身保持客观。
 *
 * <h3>缺失因子约定</h3>
 * 因子可能因基础数据不足未计算（如刚上市股票 K 线不足 250 根无法算 ROADMAP）。
 * 未计算的因子不会出现在 H2 的 {@code factors_json} 中，回测读回后
 * {@link StockFactors#has(Factor)} 返回 {@code false}。
 * 策略层应优先用 {@code has()} 判断存在性再取值：
 * <pre>{@code
 * if (factors.has(Factor.HORIZON_DIST)) {
 *     score += w * (factors.get(Factor.HORIZON_DIST) - 50);
 * }
 * }</pre>
 */
public enum Factor {

    // ── 估值 (value reads +; momentum reads 0) ──
    PE(Category.VALUATION, ctx -> {                                        // 市盈率(TTM) 强度: 越高越贵
        if (!ctx.klineOk() || ctx.insolvent()) return null;
        Double ttmEps = ctx.ttmEps();
        if (ttmEps == null || ttmEps <= 0) return null;
        return peIntensity(ctx.price() / ttmEps);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    PB(Category.VALUATION, ctx -> {                                        // 市净率 强度: 越高越贵
        if (!ctx.klineOk()) return null;
        var latest = ctx.latestFund();
        if (latest == null || latest.bps() == null || latest.bps() <= 0) return null;
        return ctx.insolvent() ? 0.0 : pbIntensity(ctx.price() / latest.bps());
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    PS(Category.VALUATION, ctx -> {                                        // 市销率 强度: 越高越贵 (Infoway 才有)
        if (!ctx.klineOk() || ctx.insolvent()) return null;
        var line = ctx.latestLine();
        var latest = ctx.latestFund();
        if (line == null || latest == null) return null;
        // 注意: revenue 为累计口径, 需年化后再算 (Q1 下不年化 PS 会虚高 4 倍)
        if (latest.revenue() != null && latest.revenue() > 0
                && latest.netProfit() != null && latest.netProfit() > 0
                && latest.eps() != null && latest.eps() > 0) {
            double shares = latest.netProfit() / latest.eps();
            double revenuePerShare = annualizeCumulative(line.reportDate(), latest.revenue()) / shares;
            if (revenuePerShare > 0) return psIntensity(ctx.price() / revenuePerShare);
        }
        return null;
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    DIVIDEND(Category.VALUATION, ctx -> {                                  // 股息率 强度: 越高越好 (EPS×30% 估算)
        if (!ctx.klineOk()) return null;
        var line = ctx.latestLine();
        var latest = ctx.latestFund();
        if (line == null || latest == null) return null;
        // 股息率: 年报 EPS × 30% 估算每股股息（A股平均分红率）
        // 仅对企业有持续盈利的股票生效; EPS≤0 的不参与
        // 注意: EPS 为累计口径, 需年化 (Q1 下不年化股息率会虚低 4 倍)
        if (latest.eps() != null && latest.eps() > 0
                && latest.netProfit() != null && latest.netProfit() > 0
                && ctx.price() > 0) {
            double estDividend = annualizeCumulative(line.reportDate(), latest.eps()) * 0.30;
            double yield = estDividend / ctx.price() * 100;
            return pctIntensity(yield, 5); // 5%=满分
        }
        return null;
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    PEG(Category.VALUATION, ctx -> {                                       // 市盈率/净利增速 (GARP核心): 越高越贵相对成长, G≤0→100
        if (!ctx.klineOk() || ctx.insolvent()) return null;
        Double ttmEps = ctx.ttmEps();
        if (ttmEps == null || ttmEps <= 0) return null;
        double ttmPe = ctx.price() / ttmEps;
        // 合成 PEG = TTM PE / 最新季净利增速（GARP 核心，全历史可用、无前视）
        // 仅 G>0 时计算：负增长已由 EPS_GROWTH(0.20) 强惩罚，PEG 专注
        // 衡量"成长股的估值合理性"，避免变成二元信号（实测 G≤0→100 占 60%）
        var line = ctx.latestLine();
        Double growthPct = line != null && line.fund() != null
            ? line.fund().netProfitYoy() : null;
        if (growthPct != null && growthPct > 0) {
            double peg = ttmPe / growthPct;
            return clamp(peg / 3.0 * 100);
        }
        return null;
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),

    // ── 质量 (value 轻+, garp +) ──
    ROE(Category.QUALITY, ctx -> {                                      // 净资产收益率 强度: 越高越好
        if (!ctx.klineOk()) return null;
        var line = ctx.latestLine();
        var latest = ctx.latestFund();
        if (latest == null) return null;
        // 原实现在 roe 缺失时 put(null)：key 存在、get() 回退 NEUTRAL(50)。
        // 这里直接产出 50，保持 has()/get()/available() 语义一致。
        return ctx.insolvent() ? 0.0
            : pctIntensity(latest.roe() != null
                ? annualizeRoe(line.reportDate(), latest.roe()) : null, 40);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    GROSS_MARGIN(Category.QUALITY, ctx -> {                             // 毛利率 强度
        if (!ctx.klineOk()) return null;
        var latest = ctx.latestFund();
        if (latest == null || latest.grossMargin() == null) return null;
        return ctx.insolvent() ? 0.0 : pctIntensity(latest.grossMargin(), 60);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    NET_MARGIN(Category.QUALITY, ctx -> {                               // 净利率 强度
        if (!ctx.klineOk()) return null;
        var latest = ctx.latestFund();
        if (latest == null || latest.netMargin() == null) return null;
        return ctx.insolvent() ? 0.0 : pctIntensity(latest.netMargin(), 40);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    STABILITY(Category.QUALITY, ctx -> {                                // 盈利稳定性 强度: 越高越稳
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut
        return ctx.stability();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),

    // ── 成长 (garp +; value 0) ──
    EPS_GROWTH(Category.GROWTH, ctx -> {                                // 盈利增速 强度
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut
        return ctx.growth().eps();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    REV_GROWTH(Category.GROWTH, ctx -> {                               // 营收增速 强度
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut
        return ctx.growth().rev();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    GROWTH_ACCEL(Category.GROWTH, ctx -> {                             // 增速加速度(环比改善): 最新期YoY−上期YoY (百分点) — 捕获"增速反转"信号
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return null;   // 原实现仅在非资不抵债时计算
        return ctx.growth().accel();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
                 // (2026-08诊断: 药明康德 2024Q1 YoY-11%→2025Q1 +89% 改善+100pp,
                 //  股价提前6-12月反映反转预期, 静态增速因子滞后3个月)

    // ── 财务健康 (value/garp +) ──
    DEBT(Category.FINANCIAL, ctx -> {                                     // 负债率 强度: 越高越杠杆(越差)
        if (!ctx.klineOk()) return null;
        var latest = ctx.latestFund();
        if (latest == null || latest.debtRatio() == null) return null;
        return ctx.insolvent() ? 0.0 : pctIntensity(latest.debtRatio(), 100);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    CURRENT_RATIO(Category.FINANCIAL, ctx -> {                            // 流动比率 强度: 越高越安全
        if (!ctx.klineOk()) return null;
        var latest = ctx.latestFund();
        if (latest == null || latest.currentRatio() == null) return null;
        return ctx.insolvent() ? 0.0 : pctIntensity(latest.currentRatio(), 3);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),

    // ── 价格/交易行为 (momentum +; value −) ──
    MOMENTUM(Category.MOMENTUM, ctx -> {           // 价格动量(中期收益/趋势) 强度: 越高涨势越强
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return momentumIntensity(ctx.stats());
    }, DataDep.KLINE),
    REL_MOMENTUM(Category.MOMENTUM, ctx -> {      // 相对强度: 个股120日收益 − 市场(000905)120日收益 强度: 越高越跑赢大盘
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        double ret = momentumRaw(ctx.stats());
        double mktRet = ctx.benchmarkMomentum();
        double rel = ret - mktRet;
        return clamp((rel + 0.3) / (0.5 + 0.3) * 100);
    }, DataDep.KLINE),
    PRICE52W(Category.MOMENTUM, ctx -> {           // 52周价位 强度: 越高越接近52周高
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return price52wIntensity(ctx.stats());
    }, DataDep.KLINE),
    VOLUME(Category.MOMENTUM, ctx -> {             // 量能趋势 强度: 越高越放量
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return volumeIntensity(ctx.stats());
    }, DataDep.KLINE),

    // ── 情绪/资金/板块 (momentum/garp 轻+) ──

    // ── 艾古理论 (三种哲学均可+) ──
    REVERSAL(Category.AIGU, ctx -> {             // 反者道之动: |动量−50| 极值 → 反转概率 强度: 越高越可能反转
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return reversalIntensity(momentumRaw(ctx.stats()));
    }, DataDep.KLINE),
    ACCUMULATION(Category.AIGU, ctx -> {         // 庄影吸筹: 缩量窄幅后放量突破 强度: 越高吸筹信号越强
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut（先于 K 线阈值）
        if (ctx.n() < 60) return null;
        return accumulationIntensity(ctx.stats());
    }, DataDep.KLINE),
    ROADMAP(Category.AIGU, ctx -> {              // 路线图阶段: 0=出货, 20=吸筹, 40=试盘, 60=洗盘, 80=主升 强度: 越高阶段越有利
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut（先于 K 线阈值）
        if (ctx.n() < 250) return null;
        return roadmapStage(ctx.stats());
    }, DataDep.KLINE),
    PATTERN_123(Category.AIGU, ctx -> {          // 一二三法则: 三段式推进结构完成度 强度: 越高越可能是第三波末端(反转前兆)
        if (!ctx.klineOk() || ctx.n() < 60) return null;
        return pattern123Intensity(ctx.close(), ctx.volume(), ctx.n());
    }, DataDep.KLINE),
    COUNTER_STRIKE(Category.AIGU, ctx -> {       // 多头逆击: 空头正盛时多头兜住抛压放量突破 强度: 越高逆击越强
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return counterStrikeIntensity(ctx.close(), ctx.high(), ctx.volume(), ctx.n());
    }, DataDep.KLINE),
    BEAR_STRIKE(Category.AIGU, ctx -> {          // 空头逆击/杀伤: 走势良好→放量不涨/放量长阴 强度: 越高空头杀伤越强(卖出信号)
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return bearStrikeIntensity(ctx.stats(), ctx.close(), ctx.high(), ctx.volume());
    }, DataDep.KLINE),
    VOL_PRICE_DIR(Category.AIGU, ctx -> {        // 量价方向: +100=价涨量缩(缩量上涨), -100=价跌量增(放量下跌), 0=同向
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return volPriceDirection(ctx.stats());
    }, DataDep.KLINE),
    VOL_UNIFORM(Category.AIGU, ctx -> {          // 量均匀度: 近20日量能变异系数越低越均匀 强度: 越高越匀速匀量(健康)
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return volumeUniformity(ctx.stats());
    }, DataDep.KLINE),
    BIDIR_DIVERGE(Category.AIGU, ctx -> {        // 双向背离: 缩量涨→放量跌→止跌的三段式确认 强度: 越高越可能是量价最佳配合
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return bidirDivergence(ctx.close(), ctx.volume(), ctx.n());
    }, DataDep.KLINE),
    SELLER_OVERHANG(Category.AIGU, ctx -> {      // 空头藏身处: 上方套牢+获利+恐慌三重压力 强度: 越高空头压力越重(不宜做多)
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return sellerOverhang(ctx.stats(), ctx.close(), ctx.high(), ctx.volume());
    }, DataDep.KLINE),
    MOMENTUM_CLIMAX(Category.AIGU, ctx -> {      // 动量高潮: 急涨+爆量+加速→消耗性末端 强度: 越高越接近趋势终结(反转前兆)
        if (!ctx.klineOk() || ctx.n() < 20) return null;
        return momentumClimax(ctx.close(), ctx.volume(), ctx.n());
    }, DataDep.KLINE),
    HORIZON_DIST(Category.AIGU, ctx -> {          // 地平线距离: 当前价vs250EMA, >50=红牌牛市区, <50=黑牌熊市区
        if (!ctx.klineOk() || ctx.n() < 250) return null;
        return horizonDistance(ctx.stats());
    }, DataDep.KLINE),
    CONSOL_ZONE(Category.AIGU, ctx -> {           // 横盘整理: 窄幅+持续+地量, 艾古最看重黑4/红4阶段 强度: 越高越典型
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return consolidationZone(ctx.stats(), ctx.close());
    }, DataDep.KLINE),
    WAVE_POSITION(Category.AIGU, ctx -> {         // 北斗七星浪位: 0-黑牌区, 100-红牌区, 其中40-50=横盘期, 85-95=主升浪
        if (!ctx.klineOk() || ctx.n() < 250) return null;
        return wavePosition(ctx.stats(), ctx.bullRelax());
    }, DataDep.KLINE),
    EFFECTIVE_VOLUME(Category.AIGU, ctx -> {       // 有效放量: 放量强度×攻击目标(上方套牢密集区/低位天量)×方向确认
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return effectiveVolume(ctx.stats(), ctx.close());
    }, DataDep.KLINE),
                    // 强度: 越高越可能是"歼灭空头有生力量"的有效放量;
                    // 无阻力无低位的孤立放量(无端放量不怀好意)得分低
    VOLUME_STRUCTURE(Category.AIGU, ctx -> {       // 量K线结构: 把平滑量序列当独立序列做形态分析(量箱体突破+量势健康)
        if (!ctx.klineOk() || ctx.n() < 60) return null;
        return volumeStructure(ctx.stats(), ctx.volume());
    }, DataDep.KLINE),
                    // 强度: 越高越处于"价未动量先动"的庄影进场形态
    ANOMALY(Category.AIGU, ctx -> {                // 逆常性("正无庄逆有庄"总纲): 该跌不跌+破位收回+缩量抗跌
        if (!ctx.klineOk() || ctx.n() < 60) return null;
        return anomalyIntensity(ctx.stats(), ctx.close(), ctx.low(), ctx.days(),
            ctx.benchmarkDailyReturns());
    }, DataDep.KLINE),
                    // 强度: 越高反常承接痕迹越重=庄影越明确

    // ── 艾古形态三件套（2026-10-20 量化方案：基座→阴出→阳现）──
    AIGU_BASE(Category.AIGU, ctx -> {          // 基座质量: 最长窄幅整理段(长度+振幅+量能萎缩) 强度: 越高基座越扎实
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return AiguPatternMetrics.baseScore(ctx.aiguStructure().base());
    }, DataDep.KLINE),
    AIGU_BEAR(Category.AIGU, ctx -> {          // 阴出质量: 杀跌腿深度+缩量+衰竭(空头三浪衰竭) 强度: 越高杀跌越到位
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return AiguPatternMetrics.bearScore(ctx.aiguStructure().bear());
    }, DataDep.KLINE),
    AIGU_STRIKE(Category.AIGU, ctx -> {        // 阳现质量: 有效放量突破(基座上沿/20日高点)+发生在阴出之后 强度: 越高歼灭越彻底
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return AiguPatternMetrics.strikeScore(ctx.aiguStructure().strike());
    }, DataDep.KLINE),
    AIGU_PULLBACK(Category.AIGU, ctx -> {        // 缩量回调质量: 近20日回调腿的深度+缩量+不破位 强度: 越高回调越健康
        if (!ctx.klineOk() || ctx.n() < 120) return null;
        return AiguPatternMetrics.pullbackScore(ctx.aiguPullback());
    }, DataDep.KLINE),

    // ── 一致预期（东财盈利预测 + 逐日采集序列）──
    EXPECT_PEG(Category.VALUATION, ctx -> {    // 预期PEG = 预期PE / 一致预期EPS增速(%)：与 PEG 同口径，越高越贵（策略赋负权）
        if (!ctx.klineOk()) return null;
        var view = ctx.consensusView();
        return view == null ? null : view.expectPeg();
    }, DataDep.CONSENSUS_CACHE, DataDep.FUNDAMENTALS, DataDep.KLINE),
    EXPECT_REVISION(Category.GROWTH, ctx -> {   // 预期修正：最近采集日EPS预测 vs 20日前 变化率：上修=乐观(成长+)
        if (!ctx.klineOk()) return null;
        var view = ctx.consensusView();
        return view == null ? null : view.expectRevision();
    }, DataDep.CONSENSUS_CACHE, DataDep.FUNDAMENTALS, DataDep.KLINE),
    MARGIN_NET_BUY(Category.SENTIMENT, ctx -> { // 融资净买入(5日累计, 亿)：杠杆资金流入(动量+/价值-)
        if (!ctx.klineOk()) return null;
        // 2026-11-09：去掉"一致预期不可用则不产出"的耦合 —— 那是旧实现把两融塞在
        // computeConsensus 里的历史残留。两融与一致预期是两个独立数据源，
        // 把前者挂死在后者上，会让两融因子在一致预期无历史时永远为空。
        var m = ctx.marginLatest();
        if (m == null || m.financeNetBuy5D() == null) return null;
        return clamp((m.financeNetBuy5D().doubleValue() + 5) / 10 * 100);  // ±5亿 → 0/100
    }, DataDep.KLINE, DataDep.MARGIN_CACHE),
    MARGIN_BAL_RATIO(Category.SENTIMENT, ctx -> { // 融资余额/流通市值(%)：杠杆拥挤度(价值-)
        if (!ctx.klineOk()) return null;
        // 同上：不再依赖一致预期是否可用
        var m = ctx.marginLatest();
        if (m == null || m.ratioPct() == null) return null;
        return clamp(m.ratioPct().doubleValue() / 5 * 100);  // 0-5% → 0-100
    }, DataDep.KLINE, DataDep.MARGIN_CACHE),

    // ── 估值历史（东财日频 PE/PB 序列）──
    PE_PCTL(Category.VALUATION, ctx -> {       // PE-TTM 自身历史分位(0-100)：越高=当前越贵(价值-)
        if (!ctx.klineOk()) return null;
        return ctx.valuationPercentile();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE, DataDep.VALUATION_CACHE),

    // ── 规模 (价值型偏好大公司=稳定性, 越大越好) ──
    REVENUE_SCALE(Category.SCALE, ctx -> {      // 营收规模 log10 归一化 强度: 越高规模越大
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut
        if (ctx.latestFund() == null) return null;
        var annualRevenue = ctx.annualRevenue();
        return annualRevenue == null ? null : scaleIntensity(annualRevenue);
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),

    // ── 深度质量 (12字段补全后新增) ──
    CASH_QUALITY(Category.DEPTH, ctx -> {        // 现金质量 opCFps/eps 强度: 越高利润现金含量越高
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return 0.0;   // 原 zeroOut
        return ctx.latestFund() == null ? null : ctx.deepQuality().cashQuality();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    ASSET_TURNOVER(Category.DEPTH, ctx -> {      // 资产周转率 revenue/totalAssets 强度: 越高运营越高效
        if (!ctx.klineOk()) return null;
        if (ctx.insolvent()) return null;   // 原实现仅在非资不抵债时解析深层质量
        return ctx.latestFund() == null ? null : ctx.deepQuality().assetTurnover();
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),
    TRUE_PROFIT(Category.DEPTH, ctx -> {         // 真实盈利: min(CASH_QUALITY, ROE) 强度: 两高才算高
        if (!ctx.has(Factor.CASH_QUALITY) || !ctx.has(Factor.ROE)) return null;
        return Math.min(ctx.value(Factor.CASH_QUALITY), ctx.value(Factor.ROE));
    }, DataDep.FUNDAMENTALS, DataDep.KLINE),

    // ── 动量增强 (momentum +) ──
    MOMENTUM_ACCEL(Category.MOMENTUM, ctx -> {           // 动量加速度: 20日动量−60日动量 强度: 越高趋势越加速
        // 原实现位于 klineOk 之外：只要求有 K 线且 n≥120
        if (ctx.stats() == null || ctx.n() < 120) return null;
        double m20 = momentumRaw20(ctx.stats());
        double m60 = momentumRaw60(ctx.stats());
        // 带宽 ±0.3（原 ±0.2，强势日 43% 饱和在 100）
        return clamp((m20 - m60 + 0.3) / 0.6 * 100);
    }, DataDep.KLINE),

    // ── 板块 RS 加速度 (value +, 逆向择时) ──

    // ── 打板/短线情绪因子 (momentum +, 实时领先) ──

    // ── 技术指标（从 K 线计算，归一化 0-100）──
    MACD_DIF(Category.TECHNICAL, FactorCalc.EXTERNAL, DataDep.KLINE, DataDep.TECH_INDICATORS),    // MACD DIF(12,26): DIF/Price [-3%,+3%] → 0-100
    RSI(Category.TECHNICAL, FactorCalc.EXTERNAL, DataDep.KLINE, DataDep.TECH_INDICATORS),         // 14日 RSI (0-100)
    BOLL_PCT_B(Category.TECHNICAL, FactorCalc.EXTERNAL, DataDep.KLINE, DataDep.TECH_INDICATORS),  // Bollinger %B = (close-lower)/(upper-lower) × 100
    BOLL_WIDTH(Category.TECHNICAL, FactorCalc.EXTERNAL, DataDep.KLINE, DataDep.TECH_INDICATORS);  // Bollinger bandwidth % = (upper-lower)/middle × 100

    private final Category category;
    private final FactorCalc calc;
    private final java.util.Set<DataDep> deps;

    /**
     * 因子声明 —— **分类、计算器、数据依赖全部写在常量上**，新增因子只改这一处。
     *
     * <p>此前分散在三处：枚举 + {@code buildDataDeps()} + {@code buildCategoryMap()}，
     * 漏一处只靠运行期断言兜底（"未覆盖全部因子"）；后来把分类/依赖收进构造参数，
     * 漏了**编译期就过不去**。现在计算公式也收进来：{@link FactorCalc} 是必填参数，
     * 新增因子必须同时给出分类、依赖与公式，{@code computeWithData} 只负责遍历。
     *
     * <p>参数顺序为 {@code (category, calc, deps...)}：Java 的可变参数必须放最后，
     * 因此计算器放在分类之后、依赖之前；分类与依赖自身的顺序语义不变。
     */
    Factor(Category category, FactorCalc calc, DataDep... deps) {
        this.category = category;
        this.calc = calc;
        this.deps = java.util.Set.copyOf(java.util.Arrays.asList(deps));
    }

    /** 该因子的计算器（每个因子都必须有；{@link FactorCalc#EXTERNAL} 表示技术指标另行计算）。 */
    public FactorCalc calc() { return calc; }

    // ═══════════════════════════════════════════════════════════════
    // 数据依赖声明 — 每个因子明确它需要哪些数据源
    // ═══════════════════════════════════════════════════════════════

    /** 因子计算依赖的数据源类型。 */
    public enum DataDep {
        /** K线文件 (FileChannel 直读, 全量历史) */
        KLINE,
        /** 基本面 fin_data H2表 (持久化, 全量历史) */
        FUNDAMENTALS,
        /** 技术指标 tech_indicators H2表 (预计算产出) */
        TECH_INDICATORS,
        /** 打板快照 LimitUpCache JSONL (每日收盘后缓存) */
        LIMIT_UP_CACHE,
        /** 一致预期 ConsensusPort JSONL (逐日采集) */
        CONSENSUS_CACHE,
        /** 融资融券 MarginPort JSONL (逐日采集) */
        MARGIN_CACHE,
        /** 估值历史 ValuationPort JSONL (东财日频 PE/PB, 逐日采集) */
        VALUATION_CACHE,
        /** 仅实时可用 (无历史数据源, precompute 自动跳过) */
        REALTIME_ONLY;

        /**
         * 稀疏源 — 只有部分日期/股票有数据（逐日采集缓存、打板快照、实时源）。
         *
         * <p>这类源"缺失是常态"：回测在读 H2 时的实时补算（{@code >30% 缺失即全市场补算}）
         * 对它们既无收益（补算后仍缺失）又代价高昂（每日期全市场重算），必须跳过。
         */
        public boolean sparse() {
            return this == LIMIT_UP_CACHE || this == CONSENSUS_CACHE
                || this == MARGIN_CACHE || this == VALUATION_CACHE
                || this == REALTIME_ONLY;
        }
    }

    /** 该因子是否依赖稀疏源（缺失属于常态，回测不做实时补算）。 */
    public boolean sparseSource() {
        var deps = dataDeps();
        if (deps == null) return false;
        for (var d : deps) if (d.sparse()) return true;
        return false;
    }

    /** 返回计算该因子所需的全部数据源。precompute 启动前据此检查数据就绪状态。 */
    public java.util.Set<DataDep> dataDeps() { return deps; }


    private static String missingFactorNames(java.util.Map<Factor, java.util.Set<DataDep>> m) {
        var missing = new java.util.ArrayList<String>();
        for (Factor f : Factor.values()) {
            if (!m.containsKey(f)) missing.add(f.name());
        }
        return String.join(", ", missing);
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子分组 — 供 UI/配置工具按类别浏览
    // ═══════════════════════════════════════════════════════════════

    public enum Category {
        VALUATION,     // 估值便宜/贵
        QUALITY,       // 盈利质量
        GROWTH,        // 成长速度
        FINANCIAL,     // 财务健康
        MOMENTUM,      // 价格动量/趋势
        TECHNICAL,     // 技术指标
        SENTIMENT,     // 情绪/资金
        AIGU,          // 艾古理论
        SCALE,         // 规模
        DEPTH          // 深度质量
    }

    /** 返回因子所属类别。 */
    public Category category() { return category; }


    private static String missingFactorNames2(java.util.Map<Factor, Category> m) {
        var missing = new java.util.ArrayList<String>();
        for (Factor f : Factor.values()) {
            if (!m.containsKey(f)) missing.add(f.name());
        }
        return String.join(", ", missing);
    }

    /** 因子强度缺省值(无数据时视为中性)。 */
    public static final double NEUTRAL = 50.0;
}
