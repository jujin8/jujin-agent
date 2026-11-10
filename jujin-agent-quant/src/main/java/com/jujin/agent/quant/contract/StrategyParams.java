package com.jujin.agent.quant.contract;


/**
 * 统一策略参数 — 一套参数、两套执行(回测 + paper 实盘)、同一物理约束。
 *
 * <p>合并此前散落在三策略的 hardcode 常量 + TechScoreUtil/TimingScoreUtil 的形状阈值。
 * 默认值严格等于现状 hardcode 值(回归保护: 改动后默认行为必须与现状一致)。
 * 风格参数取自用户 {@code InvestStyleProfile.RiskProfile} 教义(单票上限 30/15/20),
 * 不引入 backtest→analyst 模块依赖(数值在此镜像, 非引用)。
 *
 * <h3>正交拆分</h3>
 * <ul>
 *   <li>{@link FactorParams} — 四维基础分 + 特色因子(PEG/出版延迟) + 择时客观层 的形状阈值</li>
 *   <li>{@link TradeParams} — 出场时机(5类) + 仓位(单票上限/缓冲/渐进建仓) + 特色因子(凯利/板块/越跌越买/永不空仓)</li>
 *   <li>{@link TimingPolicy} — 择时哲学 DIRECTIONAL(动量跟趋势) / CONTRARIAN(价值逆向) / NEUTRAL(GARP保底仓)</li>
 * </ul>
 */
public record StrategyParams(
    String        strategyId,
    double[]      factorWeights,   // [tech, fund, sent, flow]
    FactorParams  factor,
    TradeParams   trade,
    TimingPolicy  timing
) {

    /** 按策略 id 构造默认参数 — 别名经 StrategyPlugin.canonicalId 统一规范化（单一来源）。 */
    public static StrategyParams defaultsFor(String strategyId) {
        return switch (com.jujin.agent.quant.contract.StrategyPlugin.canonicalId(strategyId)) {
            case "value"  -> value();
            case "garp"   -> garp();
            case "aigu"   -> aigu();
            // 形态还原实验通道（aigu-base / aigu-nhb）：与 aigu 同一套交易参数，
            // 只换买入门控 —— 否则对比会混入 topN/择时/仓位等无关差异。
            case "aigu-base", "aigu-nhb" -> aigu();
            // 强势回调续涨（第一方正式策略）：同交易参数，只换门控
            case "pullback" -> aigu();
            default       -> momentum();   // momentum 默认
        };
    }

    /** 序列化为 JSON(供 save 与 /api 调试)。 */
    public java.util.LinkedHashMap<String, Object> toJson() {
        var o = new java.util.LinkedHashMap<String, Object>();
        o.put("strategyId", strategyId);
        o.put("factorWeights", factorWeights);
        return o;
    }

    // ═══════════════════════════════════════════════════════════════
    // 三风格默认参数 (数值镜像自 InvestStyleProfile.RiskProfile 与三策略 hardcode)
    // ═══════════════════════════════════════════════════════════════

    /** 动量: 选股池15→持仓≤8,去弱留强,确认期3天。单票上限25%。 */
    public static StrategyParams momentum() {
        return new StrategyParams(
            "momentum",
            new double[]{0.28, 0.20, 0.32, 0.20},
            FactorParams.builder().scoreRefreshInterval(10).build(),
            TradeParams.builder("momentum")
                .topN(15).holdCount(8).singleMaxPct(25).cashBufferPct(0)
                .confirmDays(3)
                .stopLoss(0.10).takeProfit(0.25)
                .bearStopLoss(0.08)   // 熊市(regime=BEAR)止损收紧 — 2024-04 微盘崩盘日集中止损提前截断; 牛市保持 0.10 不误伤
                .bearGateBoost(12)         // 熊市(regime=BEAR)门槛 +12: 56 — 2024 全面熊市拦截弱动量开仓; 2023 结构性熊市无改善(E9 验证), 维持 12
                .weakClear(0.03)           // 指数20日跌>3% → 清仓规避下跌趋势(用户理念核心)
                .weakClearWidth(0.015)     // 市场宽度(中位个股20日涨幅)<-1.5% → 清仓(整体弱最直接度量; 阈值-1.5%>-2%>-3% 单调最优)
                .maVeto(true)              // 均线空头否决: 结构性熊市识别(2023-05 起空头比 regime 提前3月)
                .signalFloor(30).rankFloor(500)
                .entryGate(44).kellyFilter(0.05).sectorBoost(-3, 5)
                .minHolding(5)
                // chaseFilter 实验(2026-08): 近5日涨>25%拦截 → 误杀强势主升浪
                // (博迁新材 41天+47%被拦 损失123.8k), 熊市止损仅少90k → 净负, 已回退关闭
                .weakCutCount(1)
                .tieredProfit(0.30,0.25, 0.60,0.50).trailingStop(0.20,0.12).hardStop(true)
                .build(),
            TimingPolicy.trendAware()
        );
    }

    /** 价值: 选股池10→持仓≤5,集中持有,确认期20天,越跌越买。单票上限20%,缓冲15%。 */
    public static StrategyParams value() {
        return new StrategyParams(
            "value",
            new double[]{0.10, 0.60, 0.10, 0.20},
            FactorParams.builder().scoreRefreshInterval(22).publishLagDays(90).build(),
            TradeParams.builder("value")
                .topN(10).holdCount(5).singleMaxPct(20).cashBufferPct(15)
                .confirmDays(20)
                .takeProfit(0.50)
                .scoreFloor(40)
                .addScoreMin(65).maxHolding(360)
                .entryGateValue(50, 40)
                .tieredProfit(0.50,0.30, 1.00,0.50).trailingStop(0.30,0.15).hardStop(false)
                .build(),
            TimingPolicy.contrarian()
        );
    }

    /** GARP: 选股池10→持仓≤10, 确认期15天, 1.5月审视, 单票上限15%。 */
    public static StrategyParams garp() {
        return new StrategyParams(
            "garp",
            new double[]{0.30, 0.40, 0.15, 0.15},
            FactorParams.builder().scoreRefreshInterval(10).build(),
            TradeParams.builder("garp")
                .topN(10).holdCount(10).singleMaxPct(15).cashBufferPct(5)
                .confirmDays(15)
                .takeProfit(0.30)
                .minHolding(45).maxHolding(120) // 120天: 150→120 缩短死拿(金岭-31%/绿田-24% 150天死拿); 90天2024起崩(E4 +0.5% vs +24.2%)
                .scoreFloor(25).reviewInterval(45).replaceDelta(100) // E1: 禁换股(月度升级割肉是主要亏损源); scoreFloor35 误杀(E2 2024起 -21pp)
                .entryGate(35)
                .tieredProfit(0.30,0.20, 0.60,0.40).trailingStop(0.25,0.12).hardStop(false)
                .build(),
            TimingPolicy.neutral()
        );
    }

    /**
     * 艾古: 选股池10→持仓≤4, 确认期10天, 单票上限20%。
     *
     * <p>2026-10 改进（回测 2025-01~2026-09 基线 -3.21% → +21.56%）：
     * <ul>
     *   <li>scoreFloor 35→40：提高 AIGU 反转信号门槛</li>
     *   <li>maxHolding 200→150：缩短持仓周期</li>
     *   <li>新增量价确认退出（跌幅≥7% 且 量≥2.5倍均量 且 浮盈<5%）</li>
     * </ul>
     *
     * <p><strong>硬止损实验结论</strong>：启用 hardStop 后交易次数暴增（6→40~92笔），
     * PortfolioConstruction 的峰值回撤止损在震荡中反复触发，不断"高买低卖"累积亏损。
     * 三轮实验（15%/20%/25%）均显著差于基线，故保持 hardStop=false。
     * 艾古策略的止损由信号驱动（空头逆击/路线图/AIGU反转/量价确认），
     * 价格硬止损与"跟着路线图走"哲学冲突。
     *
     * <p><strong>第五轮实验结论</strong>：scoreFloor 40→45 + maxHolding 150→120 +
     * 量价确认 7%/2.5→5%/2.0 导致收益从 +21.56% 暴跌至 -25.1%。
     * 说明第四轮参数已是局部最优，进一步激进调整会破坏策略平衡。
     */
    public static StrategyParams aigu() {
        return new StrategyParams(
            "aigu",
            new double[]{0.50, 0.10, 0.20, 0.20},
            FactorParams.builder().scoreRefreshInterval(10).build(),
            TradeParams.builder("aigu")
                .topN(10).holdCount(4).singleMaxPct(20).cashBufferPct(5)
                .confirmDays(10)
                .stopLoss(0.25).takeProfit(0.20)
                .minHolding(0).maxHolding(150)
                .scoreFloor(40)
                // 2026-10: 艾古改为"形态标准"驱动（AiguStrategy.AIGU_GATE=50 常量），
                // 此参数仅作文档性参考，实际门槛由形态谓词五条件合取决定
                .entryGate(50)
                .tieredProfit(0.50,0.30, 1.00,0.50).trailingStop(0.30,0.15)
                .hardStop(false)
                .build(),
            TimingPolicy.neutral()
        );
    }

    // ═══════════════════════════════════════════════════════════════

    public record FactorParams(
        double rsiOverbought,         // RSI 超买阈值 (>此值扣过热) 默认70
        double momentumLookbackStrong,// chg5d 强势阈值 默认5
        double liquidityFloor,        // 流动性/换手地板 (scoreLiquidity 用) 默认0
        int    scoreRefreshInterval,  // 评分刷新间隔(交易日) 动量5/价值20/GARP10
        int    publishLagDays,        // 基本面出版延迟(仅价值): 报告日+此天才视为公布 默认0
        TimingParams timingParams     // 择时客观层(指数趋势/回撤/波动率) 形状阈值
    ) {
        public static Builder builder() { return new Builder(); }
        public static class Builder {
            double rsiOverbought = 70;
            double momentumLookbackStrong = 5;
            double liquidityFloor = 0;
            int    scoreRefreshInterval = 5;
            int    publishLagDays = 0;
            TimingParams timingParams = TimingParams.DEFAULT;
            public Builder rsiOverbought(double v) { this.rsiOverbought = v; return this; }
            public Builder momentumLookbackStrong(double v) { this.momentumLookbackStrong = v; return this; }
            public Builder liquidityFloor(double v) { this.liquidityFloor = v; return this; }
            public Builder scoreRefreshInterval(int v) { this.scoreRefreshInterval = v; return this; }
            public Builder publishLagDays(int v) { this.publishLagDays = v; return this; }
            public Builder timingParams(TimingParams v) { this.timingParams = v; return this; }
            public FactorParams build() {
                return new FactorParams(rsiOverbought, momentumLookbackStrong,
                    liquidityFloor, scoreRefreshInterval, publishLagDays, timingParams);
            }
        }
    }

    /** 择时客观层: 指数趋势/回撤/波动率的评估阈值(三风格共用同一客观评估)。 */
    public record TimingParams(
        int maShort, int maMid, int maLong,    // MA 周期 默认 10/20/60
        double[] ddUpBands,   // 回撤分档(深度→加分): {0.05,+15, 0.10,+5}
        double[] ddDownBands, // 回撤分档(深度→扣分): {0.15,-10, 0.20,-20}
        double[] volBands,    // 波动率分档: {0.15,+15, 0.25,+5, 0.30,-5, 0.40,-15}
        double[] volRatioBands // 量比分档: {1.5,+8, 1.0,+3, 0.5,-3}
    ) {
        public static final TimingParams DEFAULT = new TimingParams(
            10, 20, 60,
            new double[]{0.05, 15, 0.10, 5},
            new double[]{0.15, -10, 0.20, -20},
            new double[]{0.15, 15, 0.25, 5, 0.30, -5, 0.40, -15},
            new double[]{1.5, 8, 1.0, 3, 0.5, -3}
        );
    }

    // ═══════════════════════════════════════════════════════════════
    // 交易参数 (出场 + 仓位 + 特色因子), 每风格一份
    // ═══════════════════════════════════════════════════════════════

    public record TradeParams(
        String  strategyId,
        int     topN,                 // 选股池大小 —— **当前无消费方**（全市场评分不看它，仓位看 holdCount）
        int     holdCount,            // 实际持仓数(≤ topN,独立于选股池)
        double  singleMaxPct,         // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
        double  cashBufferPct,        // 账户级机动现金缓冲%
        int     confirmDays,          // 进场确认期(交易日):首仓→观察→补满
        // —— 出场时机 (5类) ——
        double  stopLoss,             // 价格硬止损(enableHardStop=true 时生效)
        double  takeProfit,           // 价格止盈(价值/GARP 策略层)
        double  signalFloor,          // 个股信号反转(动量分/基本面分/garp分跌破)
        int     rankFloor,            // 动量排名坠落
        double  scoreFloor,           // 价值/GARP 评分破位
        // —— 价值越跌越买(加仓侧, 非出场) ——
        double  addScoreMin,          // 加仓门槛: valueScore ≥ 此值才加仓
        int     entryValueMin, int entryFundMin,  // 价值双门控
        double  entryGate,            // 通用入场门控(动量/garp/aigu 单分阈值)
        // —— GARP 时间止损/换股 ——
        int     minHolding, int maxHolding, int reviewInterval, double replaceDelta,
        // —— 动能止盈(通用) ——
        double  tier1Gain, double tier1Pct,   // 阶梯1: 获利≥tier1Gain 时卖 tier1Pct 仓位
        double  tier2Gain, double tier2Pct,   // 阶梯2: 获利≥tier2Gain 时卖 tier2Pct 仓位
        double  trailTrigger,                 // 移动止盈触发线: 峰值收益≥此值才启用
        double  trailDrawdown,                // 移动止盈回撤线: 从峰值回撤≥此值→全出
        boolean enableHardStop,               // 是否启用硬百分比止损
        // —— 动量特色 ——
        double  kellyFilter,          // 凯利过滤(正期望才进)
        double  sectorBoostMin, double sectorBoostMax, // 板块热度补正区间
        int     weakCutCount,         // 去弱留强:每轮砍掉最弱的几只
        double  chopGateBoost,        // 横盘市(regime=CHOP)入场门槛加成 — 避免横盘追高-止损循环
        double  bearGateBoost,        // 熊市(regime=BEAR)入场门槛加成 — 弱市中反弹日 timingScore 仍高,
                                      // 择时不足以防御, 需在门槛层拦截新开仓(等效低仓位运行)
        double  bearStopLoss,         // 熊市(regime=BEAR)峰值回撤止损阈值 — 牛市震荡频繁时用宽止损避免被震出
        double  overheatThreshold,    // 市场过热闸门: 基准20日涨幅超此值(如0.25=25%)判定过热
        double  overheatGateBoost,    // 过热时入场门槛加成(打击主升末段追高)
        double  weakThreshold,        // 市场转弱闸门: 基准20日涨幅低于此值(如-0.05)判定转弱
        double  weakGateBoost,        // 转弱时入场门槛大幅加成(等效拦截新开仓, 避免市场转弱期追强势股)
        double  weakClearThreshold,   // 下跌趋势清仓闸门: 基准20日跌幅超此值(如0.03=3%)→清仓规避
        double  weakClearWidth,       // 市场宽度清仓闸门: 全市场中位个股20日跌幅超此值(如0.015=1.5%)→清仓规避
        boolean maVeto,               // 均线空头否决: 基准MA20<MA60<MA200 空头排列→禁止新开仓(暴涨解除)
        double  chaseFilter           // 入场降追高: 个股近5日涨幅超此值(如0.25=25%)→暂缓买入等回踩(默认0=关闭)
    ) {
        public static Builder builder(String strategyId) { return new Builder(strategyId); }

        /**
         * "最多持有 N 只"的覆盖副本 —— 回测接口的 {@code topN} 就是这个语义。
         *
         * <p>为什么改的是 {@code holdCount} 而不是只有 {@code topN}：真正决定仓位数量的是
         * {@code holdCount}（组合构建 {@code slots = min(holdCount, targetCount) - 已持仓}），
         * 而 {@code topN} 只是选股池宽度。只改池不改持仓，接口上会显得"传了没用"。
         * 两者一起收窄，才和"给我前 10 名的组合"这个说法对得上。
         *
         * <p>它只是**上限**：真正持有几只还受择时 {@code targetCount} 约束
         * （趋势差时自己就会降到 3 只/1 只/空仓）。传大于默认值的 {@code cap} 不会让策略多拿票。
         *
         * @param cap 最多持有几只（&lt;=0 表示不覆盖，原样返回）
         */
        public TradeParams withHoldingCap(int cap) {
            if (cap <= 0) return this;
            // holdCount=0 在语义上是"永不建仓"，被 cap 意外压成 0 会静默变成空仓策略，
            // 所以下限兜到 1；真正要空仓由择时 targetCount 决定。
            int hold = Math.max(1, Math.min(holdCount, cap));
            // 逐字段复制而不是 new TradeParams(...)：41 个字段按位传参错一位就是静默的语义漂移。
            // 用 Builder（具名方法）漏掉的字段会退回默认值 —— 由 StrategyParamsHoldingCapTest 兜住。
            return builder(strategyId)
                .topN(topN).holdCount(hold)
                .singleMaxPct(singleMaxPct).cashBufferPct(cashBufferPct)
                .confirmDays(confirmDays)
                .stopLoss(stopLoss).takeProfit(takeProfit)
                .signalFloor(signalFloor).rankFloor(rankFloor).scoreFloor(scoreFloor)
                .addScoreMin(addScoreMin)
                .entryGateValue(entryValueMin, entryFundMin)
                .entryGate(entryGate)
                .minHolding(minHolding).maxHolding(maxHolding)
                .reviewInterval(reviewInterval).replaceDelta(replaceDelta)
                .tieredProfit(tier1Gain, tier1Pct, tier2Gain, tier2Pct)
                .trailingStop(trailTrigger, trailDrawdown)
                .hardStop(enableHardStop)
                .kellyFilter(kellyFilter)
                .sectorBoost(sectorBoostMin, sectorBoostMax)
                .weakCutCount(weakCutCount)
                .chopGateBoost(chopGateBoost)
                .bearGateBoost(bearGateBoost)
                .bearStopLoss(bearStopLoss)
                .overheatGate(overheatThreshold, overheatGateBoost)
                .weakGate(weakThreshold, weakGateBoost)
                .weakClear(weakClearThreshold)
                .weakClearWidth(weakClearWidth)
                .maVeto(maVeto)
                .chaseFilter(chaseFilter)
                .build();
        }

        public static class Builder {
            final String strategyId;
            int topN = 10; int holdCount = 5; double singleMaxPct = 100; double cashBufferPct = 0;
            int confirmDays = 10;
            double stopLoss = 0.10; double takeProfit = 0.25;
            double signalFloor = 30; int rankFloor = 200; double scoreFloor = 40;
            double addScoreMin = 65;
            int entryValueMin = 0; int entryFundMin = 0; double entryGate = 50;
            int minHolding = 0; int maxHolding = 0; int reviewInterval = 30; double replaceDelta = 15;
            double kellyFilter = 0.05; double sectorBoostMin = -3; double sectorBoostMax = 5;
            int weakCutCount = 0;
            double chopGateBoost = 0; // 横盘门槛加成默认 0（momentum 配置生效）
            double bearGateBoost = 0; // 熊市门槛加成默认 0（momentum 配置生效）
            double bearStopLoss = 0;  // 熊市止损默认 0=不区分（momentum 配置生效）
            double overheatThreshold = 0; double overheatGateBoost = 0; // 过热闸门默认关闭
            double weakThreshold = 0; double weakGateBoost = 0;         // 转弱闸门默认关闭
            double weakClearThreshold = 0; // 下跌趋势清仓默认关闭（momentum 配置生效）
            double weakClearWidth = 0;      // 市场宽度清仓默认关闭（momentum 配置生效）
            boolean maVeto = false;         // 均线空头否决默认关闭（momentum 配置生效）
            double chaseFilter = 0;         // 追高过滤默认关闭（momentum 配置生效）
            // 动能止盈默认值
            double tier1Gain = 0.50; double tier1Pct = 0.30;   // 50%收益卖30%
            double tier2Gain = 1.00; double tier2Pct = 0.50;   // 100%收益卖50%
            double trailTrigger = 0.30; double trailDrawdown = 0.15; // 30%移动止盈
            boolean enableHardStop = false; // 硬止损默认关闭 — 接通后按 stopLoss 全仓退出
            Builder(String strategyId) { this.strategyId = strategyId; }
            public Builder topN(int v){topN=v;return this;}
            public Builder holdCount(int v){holdCount=v;return this;}
            public Builder confirmDays(int v){confirmDays=v;return this;}
            public Builder singleMaxPct(double v){singleMaxPct=v;return this;}
            public Builder cashBufferPct(double v){cashBufferPct=v;return this;}
            public Builder stopLoss(double v){stopLoss=v;return this;}
            public Builder takeProfit(double v){takeProfit=v;return this;}
            public Builder signalFloor(double v){signalFloor=v;return this;}
            public Builder rankFloor(int v){rankFloor=v;return this;}
            public Builder scoreFloor(double v){scoreFloor=v;return this;}
            public Builder addScoreMin(double v){addScoreMin=v;return this;}
            public Builder entryValueMin(int v){entryValueMin=v;return this;}
            public Builder entryFundMin(int v){entryFundMin=v;return this;}
            public Builder entryGateValue(int v, int f){entryValueMin=v;entryFundMin=f;return this;}
            public Builder entryGate(double v){entryGate=v;return this;}
            public Builder minHolding(int v){minHolding=v;return this;}
            public Builder maxHolding(int v){maxHolding=v;return this;}
            public Builder reviewInterval(int v){reviewInterval=v;return this;}
            public Builder replaceDelta(double v){replaceDelta=v;return this;}
            public Builder kellyFilter(double v){kellyFilter=v;return this;}
            public Builder sectorBoost(double lo, double hi){sectorBoostMin=lo;sectorBoostMax=hi;return this;}
            public Builder weakCutCount(int v){weakCutCount=v;return this;}
            public Builder chopGateBoost(double v){chopGateBoost=v;return this;}
            public Builder bearGateBoost(double v){bearGateBoost=v;return this;}
            public Builder bearStopLoss(double v){bearStopLoss=v;return this;}
            public Builder overheatGate(double threshold, double boost) {
                overheatThreshold = threshold; overheatGateBoost = boost; return this;
            }
            public Builder weakGate(double threshold, double boost) {
                weakThreshold = threshold; weakGateBoost = boost; return this;
            }
            public Builder weakClear(double threshold) { weakClearThreshold = threshold; return this; }
            public Builder weakClearWidth(double threshold) { weakClearWidth = threshold; return this; }
            public Builder maVeto(boolean v) { maVeto = v; return this; }
            public Builder chaseFilter(double v) { chaseFilter = v; return this; }
            public TradeParams build() {
                return new TradeParams(strategyId, topN, holdCount, singleMaxPct, cashBufferPct,
                    confirmDays, stopLoss, takeProfit, signalFloor, rankFloor, scoreFloor,
                    addScoreMin, entryValueMin, entryFundMin, entryGate,
                    minHolding, maxHolding, reviewInterval, replaceDelta,
                    tier1Gain, tier1Pct, tier2Gain, tier2Pct,
                    trailTrigger, trailDrawdown, enableHardStop,
                    kellyFilter, sectorBoostMin, sectorBoostMax, weakCutCount, chopGateBoost,
                    bearGateBoost, bearStopLoss,
                    overheatThreshold, overheatGateBoost, weakThreshold, weakGateBoost,
                    weakClearThreshold, weakClearWidth, maVeto, chaseFilter);
            }
            // 动能止盈配置
            public Builder tieredProfit(double t1Gain, double t1Pct, double t2Gain, double t2Pct) {
                this.tier1Gain=t1Gain; this.tier1Pct=t1Pct;
                this.tier2Gain=t2Gain; this.tier2Pct=t2Pct; return this;
            }
            public Builder trailingStop(double trigger, double drawdown) {
                this.trailTrigger=trigger; this.trailDrawdown=drawdown; return this;
            }
            public Builder hardStop(boolean enable) { this.enableHardStop=enable; return this; }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 择时哲学 (应对层, 按风格分化)
    // ═══════════════════════════════════════════════════════════════

    public enum TimingMode { DIRECTIONAL, CONTRARIAN, NEUTRAL, TREND_AWARE }

    public record TimingPolicy(
        TimingMode mode,
        double[] directionalBands,   // DIRECTIONAL/NEUTRAL: {t5,t3,t1, minSlot}
        double   contrarianDeepBear, // CONTRARIAN: 60日回撤>此值=深熊开仓窗口 默认0.25
        double   contrarianMild,     // 轻度回撤阈值 默认0.15
        int[]    contrarianSlots     // {常态, 轻度, 深熊} 目标仓位 默认 {3,4,5}
    ) {
        // 防御性拷贝，防止外部修改数组内容破坏不可变性
        public TimingPolicy {
            directionalBands = directionalBands != null ? directionalBands.clone() : new double[0];
            contrarianSlots = contrarianSlots != null ? contrarianSlots.clone() : new int[0];
        }
        /** 动量趋势研判: 强势满仓,弱势空仓。65→5, 50→3, 40→1, else→0 */
        public static TimingPolicy trendAware() {
            return new TimingPolicy(TimingMode.TREND_AWARE,
                new double[]{65, 50, 40, 0}, 0.25, 0.15, new int[]{3, 4, 5});
        }
        /** 价值: 逆向, 指数越弱/回撤越深→可部署越多. A股深熊窗口右移>25%。 */
        public static TimingPolicy contrarian() {
            return new TimingPolicy(TimingMode.CONTRARIAN,
                new double[]{75, 60, 45, 0}, 0.25, 0.15, new int[]{3, 4, 5});
        }
        /** GARP: 中性, 保底3只分散, 强势5只 (65/35→5/3, floor=3)。 */
        public static TimingPolicy neutral() {
            return new TimingPolicy(TimingMode.NEUTRAL,
                new double[]{65, 35, 20, 3}, 0.25, 0.15, new int[]{3, 4, 5});
        }

        /** 由市场状态分 + 60日回撤深度 → 目标持仓数。 */
        public int targetCount(double timingScore, double drawdownDepth) {
            return switch (mode) {
                // DIRECTIONAL: 4档+保底1只。75→5, 60→3, 40→1, else→1(永不空仓)
                case DIRECTIONAL -> {
                    int[] targets = {5, 3, 1, 1};
                    for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                        if (timingScore >= directionalBands[i]) yield targets[i];
                    }
                    yield 1; // 永不空仓
                }
                // TREND_AWARE: 趋势强势满仓,弱势可空仓。65→5, 50→3, 40→1, else→0
                case TREND_AWARE -> {
                    int[] targets = {5, 3, 1, 0};
                    for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                        if (timingScore >= directionalBands[i]) yield targets[i];
                    }
                    yield 0; // 弱趋势→空仓等待
                }
                case NEUTRAL     -> slotFor(timingScore, 65, 35, 20, 3, 3);  // GARP: ≥3只分散
                case CONTRARIAN  -> {
                    // 逆向: 回撤越深→越多; 常态不下于3
                    if (drawdownDepth > contrarianDeepBear) yield contrarianSlots[2]; // 深熊5
                    if (drawdownDepth > contrarianMild)    yield contrarianSlots[1]; // 轻度4
                    yield contrarianSlots[0];                                            // 常态3
                }
            };
        }

        private static int slotFor(double score, double t5, double t3, double t1,
                                    int t1Slot, int floor) {
            if (score >= t5) return 5;
            if (score >= t3) return 3;
            if (score >= t1) return t1Slot;
            return floor;
        }
    }
}
