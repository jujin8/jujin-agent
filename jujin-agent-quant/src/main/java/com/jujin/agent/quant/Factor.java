package com.jujin.agent.quant;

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
    PE,          // 市盈率(TTM) 强度: 越高越贵
    PB,          // 市净率 强度: 越高越贵
    PS,          // 市销率 强度: 越高越贵 (Infoway 才有)
    DIVIDEND,    // 股息率 强度: 越高越好 (EPS×30% 估算)
    PEG,         // 市盈率/净利增速 (GARP核心): 越高越贵相对成长, G≤0→100

    // ── 质量 (value 轻+, garp +) ──
    ROE,         // 净资产收益率 强度: 越高越好
    GROSS_MARGIN,// 毛利率 强度
    NET_MARGIN,  // 净利率 强度
    STABILITY,   // 盈利稳定性 强度: 越高越稳

    // ── 成长 (garp +; value 0) ──
    EPS_GROWTH,  // 盈利增速 强度
    REV_GROWTH,  // 营收增速 强度
    GROWTH_ACCEL,// 增速加速度(环比改善): 最新期YoY−上期YoY (百分点) — 捕获"增速反转"信号
                 // (2026-08诊断: 药明康德 2024Q1 YoY-11%→2025Q1 +89% 改善+100pp,
                 //  股价提前6-12月反映反转预期, 静态增速因子滞后3个月)

    // ── 财务健康 (value/garp +) ──
    DEBT,        // 负债率 强度: 越高越杠杆(越差)
    CURRENT_RATIO,// 流动比率 强度: 越高越安全

    // ── 价格/交易行为 (momentum +; value −) ──
    MOMENTUM,    // 价格动量(中期收益/趋势) 强度: 越高涨势越强
    REL_MOMENTUM,// 相对强度: 个股120日收益 − 市场(000905)120日收益 强度: 越高越跑赢大盘
    PRICE52W,    // 52周价位 强度: 越高越接近52周高
    VOLUME,      // 量能趋势 强度: 越高越放量

    // ── 情绪/资金/板块 (momentum/garp 轻+) ──

    // ── 艾古理论 (三种哲学均可+) ──
    REVERSAL,      // 反者道之动: |动量−50| 极值 → 反转概率 强度: 越高越可能反转
    ACCUMULATION,  // 庄影吸筹: 缩量窄幅后放量突破 强度: 越高吸筹信号越强
    ROADMAP,       // 路线图阶段: 0=出货, 20=吸筹, 40=试盘, 60=洗盘, 80=主升 强度: 越高阶段越有利
    PATTERN_123,   // 一二三法则: 三段式推进结构完成度 强度: 越高越可能是第三波末端(反转前兆)
    COUNTER_STRIKE,// 多头逆击: 空头正盛时多头兜住抛压放量突破 强度: 越高逆击越强
    BEAR_STRIKE,   // 空头逆击/杀伤: 走势良好→放量不涨/放量长阴 强度: 越高空头杀伤越强(卖出信号)
    VOL_PRICE_DIR, // 量价方向: +100=价涨量缩(缩量上涨), -100=价跌量增(放量下跌), 0=同向
    VOL_UNIFORM,   // 量均匀度: 近20日量能变异系数越低越均匀 强度: 越高越匀速匀量(健康)
    BIDIR_DIVERGE, // 双向背离: 缩量涨→放量跌→止跌的三段式确认 强度: 越高越可能是量价最佳配合
    SELLER_OVERHANG,// 空头藏身处: 上方套牢+获利+恐慌三重压力 强度: 越高空头压力越重(不宜做多)
    MOMENTUM_CLIMAX,// 动量高潮: 急涨+爆量+加速→消耗性末端 强度: 越高越接近趋势终结(反转前兆)
    HORIZON_DIST,   // 地平线距离: 当前价vs250EMA, >50=红牌牛市区, <50=黑牌熊市区
    CONSOL_ZONE,    // 横盘整理: 窄幅+持续+地量, 艾古最看重黑4/红4阶段 强度: 越高越典型
    WAVE_POSITION,  // 北斗七星浪位: 0-黑牌区, 100-红牌区, 其中40-50=横盘期, 85-95=主升浪
    EFFECTIVE_VOLUME,// 有效放量: 放量强度×攻击目标(上方套牢密集区/低位天量)×方向确认
                    // 强度: 越高越可能是"歼灭空头有生力量"的有效放量;
                    // 无阻力无低位的孤立放量(无端放量不怀好意)得分低
    VOLUME_STRUCTURE,// 量K线结构: 把平滑量序列当独立序列做形态分析(量箱体突破+量势健康)
                    // 强度: 越高越处于"价未动量先动"的庄影进场形态
    ANOMALY,         // 逆常性("正无庄逆有庄"总纲): 该跌不跌+破位收回+缩量抗跌
                    // 强度: 越高反常承接痕迹越重=庄影越明确

    // ── 艾古形态三件套（2026-10-20 量化方案：基座→阴出→阳现）──
    AIGU_BASE,   // 基座质量: 最长窄幅整理段(长度+振幅+量能萎缩) 强度: 越高基座越扎实
    AIGU_BEAR,   // 阴出质量: 杀跌腿深度+缩量+衰竭(空头三浪衰竭) 强度: 越高杀跌越到位
    AIGU_STRIKE, // 阳现质量: 有效放量突破(基座上沿/20日高点)+发生在阴出之后 强度: 越高歼灭越彻底
    AIGU_PULLBACK, // 缩量回调质量: 近20日回调腿的深度+缩量+不破位 强度: 越高回调越健康

    // ── 一致预期（东财盈利预测 + 逐日采集序列）──
    EXPECT_PEG,      // 预期PEG = 预期PE / 一致预期EPS增速(%)：与 PEG 同口径，越高越贵（策略赋负权）
    EXPECT_REVISION,// 预期修正：最近采集日EPS预测 vs 20日前 变化率：上修=乐观(成长+)
    MARGIN_NET_BUY, // 融资净买入(5日累计, 亿)：杠杆资金流入(动量+/价值-)
    MARGIN_BAL_RATIO,// 融资余额/流通市值(%)：杠杆拥挤度(价值-)

    // ── 估值历史（东财日频 PE/PB 序列）──
    PE_PCTL,         // PE-TTM 自身历史分位(0-100)：越高=当前越贵(价值-)

    // ── 规模 (价值型偏好大公司=稳定性, 越大越好) ──
    REVENUE_SCALE,// 营收规模 log10 归一化 强度: 越高规模越大

    // ── 深度质量 (12字段补全后新增) ──
    CASH_QUALITY,    // 现金质量 opCFps/eps 强度: 越高利润现金含量越高
    ASSET_TURNOVER,  // 资产周转率 revenue/totalAssets 强度: 越高运营越高效
    TRUE_PROFIT,     // 真实盈利: min(CASH_QUALITY, ROE) 强度: 两高才算高

    // ── 动量增强 (momentum +) ──
    MOMENTUM_ACCEL,    // 动量加速度: 20日动量−60日动量 强度: 越高趋势越加速

    // ── 板块 RS 加速度 (value +, 逆向择时) ──

    // ── 打板/短线情绪因子 (momentum +, 实时领先) ──

    // ── 技术指标（从 K 线计算，归一化 0-100）──
    MACD_DIF,    // MACD DIF(12,26): DIF/Price [-3%,+3%] → 0-100
    RSI,         // 14日 RSI (0-100)
    BOLL_PCT_B,  // Bollinger %B = (close-lower)/(upper-lower) × 100
    BOLL_WIDTH;  // Bollinger bandwidth % = (upper-lower)/middle × 100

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
        /** 一致预期 ConsensusCache JSONL (逐日采集) */
        CONSENSUS_CACHE,
        /** 融资融券 MarginCache JSONL (逐日采集) */
        MARGIN_CACHE,
        /** 估值历史 ValuationCache JSONL (东财日频 PE/PB, 逐日采集) */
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
    public java.util.Set<DataDep> dataDeps() { return DATA_DEPS.get(this); }

    private static final java.util.Map<Factor, java.util.Set<DataDep>> DATA_DEPS = buildDataDeps();

    private static java.util.Map<Factor, java.util.Set<DataDep>> buildDataDeps() {
        var m = new java.util.EnumMap<Factor, java.util.Set<DataDep>>(Factor.class);
        var kline          = java.util.Set.of(DataDep.KLINE);
        var fund           = java.util.Set.of(DataDep.KLINE, DataDep.FUNDAMENTALS);
        var klineTech      = java.util.Set.of(DataDep.KLINE, DataDep.TECH_INDICATORS);
        var klineFund      = java.util.Set.of(DataDep.KLINE, DataDep.FUNDAMENTALS);
        var limitUp        = java.util.Set.of(DataDep.LIMIT_UP_CACHE, DataDep.REALTIME_ONLY);
        var klineFundConsensus = java.util.Set.of(DataDep.KLINE, DataDep.FUNDAMENTALS, DataDep.CONSENSUS_CACHE);
        var klineMargin    = java.util.Set.of(DataDep.KLINE, DataDep.MARGIN_CACHE);
        var limitUpDerived = java.util.Set.of(DataDep.LIMIT_UP_CACHE);

        // ── 估值 ──
        m.put(PE, klineFund);
        m.put(PB, klineFund);
        m.put(PS, klineFund);
        m.put(DIVIDEND, klineFund);
        m.put(PEG, klineFund);
        // ── 一致预期 / 两融（逐日采集缓存）──
        m.put(EXPECT_PEG, klineFundConsensus);
        m.put(EXPECT_REVISION, klineFundConsensus);
        m.put(MARGIN_NET_BUY, klineMargin);
        m.put(MARGIN_BAL_RATIO, klineMargin);
        m.put(PE_PCTL, java.util.Set.of(DataDep.KLINE, DataDep.FUNDAMENTALS, DataDep.VALUATION_CACHE));
        // ── 质量 ──
        m.put(ROE, fund);
        m.put(GROSS_MARGIN, fund);
        m.put(NET_MARGIN, fund);
        m.put(STABILITY, fund);
        // ── 成长 ──
        m.put(EPS_GROWTH, fund);
        m.put(REV_GROWTH, fund);
        m.put(GROWTH_ACCEL, fund);
        // ── 财务健康 ──
        m.put(DEBT, fund);
        m.put(CURRENT_RATIO, fund);
        // ── 价格/动量 ──
        m.put(MOMENTUM, kline);
        m.put(PRICE52W, kline);
        m.put(VOLUME, kline);
        // ── 情绪/资金 ──
        // ── 艾古 ──
        m.put(REVERSAL, kline);
        m.put(ACCUMULATION, kline);
        m.put(ROADMAP, kline);
        m.put(PATTERN_123, kline);
        m.put(COUNTER_STRIKE, kline);
        m.put(BEAR_STRIKE, kline);
        m.put(VOL_PRICE_DIR, kline);
        m.put(VOL_UNIFORM, kline);
        m.put(BIDIR_DIVERGE, kline);
        m.put(SELLER_OVERHANG, kline);
        m.put(MOMENTUM_CLIMAX, kline);
        m.put(HORIZON_DIST, kline);
        m.put(CONSOL_ZONE, kline);
        m.put(WAVE_POSITION, kline);
        m.put(EFFECTIVE_VOLUME, kline);
        m.put(VOLUME_STRUCTURE, kline);
        m.put(ANOMALY, kline); // 含基准指数日线（同 KlineStore，index 子目录）
        m.put(AIGU_BASE, kline);
        m.put(AIGU_BEAR, kline);
        m.put(AIGU_STRIKE, kline);
        m.put(AIGU_PULLBACK, kline);
    // ── 规模 ──
    m.put(REVENUE_SCALE, fund);
        // ── 深度质量 ──
    m.put(CASH_QUALITY, fund);
    m.put(ASSET_TURNOVER, fund);
    m.put(TRUE_PROFIT, klineFund);
    // ── 动量增强 ──
    m.put(MOMENTUM_ACCEL, kline);
    m.put(REL_MOMENTUM, kline);
    // ── 技术指标 ──
    m.put(MACD_DIF, klineTech);
    m.put(RSI, klineTech);
    m.put(BOLL_PCT_B, klineTech);
    m.put(BOLL_WIDTH, klineTech);
        // 防御：确保每个 Factor 枚举值都有 DataDep 注册，防止新增因子遗漏导致 NPE。
        // 显式 throw（不用 assert：生产 java 默认无 -ea，assert 静默失效，
        // 遗漏会延迟到 StrategyPlugin 自检 NPE，难定位）。
        if (m.size() != Factor.values().length) {
            throw new IllegalStateException(
                "DATA_DEPS 未覆盖全部因子！缺失: " + missingFactorNames(m));
        }
        return java.util.Collections.unmodifiableMap(m);
    }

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
    public Category category() { return CATEGORY_MAP.get(this); }

    private static final java.util.Map<Factor, Category> CATEGORY_MAP = buildCategoryMap();

    private static java.util.Map<Factor, Category> buildCategoryMap() {
        var m = new java.util.EnumMap<Factor, Category>(Factor.class);
        m.put(PE, Category.VALUATION);
        m.put(PB, Category.VALUATION);
        m.put(PS, Category.VALUATION);
        m.put(DIVIDEND, Category.VALUATION);
        m.put(PEG, Category.VALUATION);
        m.put(ROE, Category.QUALITY);
        m.put(GROSS_MARGIN, Category.QUALITY);
        m.put(NET_MARGIN, Category.QUALITY);
        m.put(STABILITY, Category.QUALITY);
        m.put(EPS_GROWTH, Category.GROWTH);
        m.put(REV_GROWTH, Category.GROWTH);
        m.put(GROWTH_ACCEL, Category.GROWTH);
        m.put(DEBT, Category.FINANCIAL);
        m.put(CURRENT_RATIO, Category.FINANCIAL);
        m.put(MOMENTUM, Category.MOMENTUM);
        m.put(PRICE52W, Category.MOMENTUM);
        m.put(VOLUME, Category.MOMENTUM);
        m.put(MOMENTUM_ACCEL, Category.MOMENTUM);
        m.put(REL_MOMENTUM, Category.MOMENTUM);
        m.put(REVERSAL, Category.AIGU);
        m.put(ACCUMULATION, Category.AIGU);
        m.put(ROADMAP, Category.AIGU);
        m.put(PATTERN_123, Category.AIGU);
        m.put(COUNTER_STRIKE, Category.AIGU);
        m.put(BEAR_STRIKE, Category.AIGU);
        m.put(VOL_PRICE_DIR, Category.AIGU);
        m.put(VOL_UNIFORM, Category.AIGU);
        m.put(BIDIR_DIVERGE, Category.AIGU);
        m.put(SELLER_OVERHANG, Category.AIGU);
        m.put(MOMENTUM_CLIMAX, Category.AIGU);
        m.put(HORIZON_DIST, Category.AIGU);
        m.put(CONSOL_ZONE, Category.AIGU);
        m.put(WAVE_POSITION, Category.AIGU);
        m.put(EFFECTIVE_VOLUME, Category.AIGU);
        m.put(VOLUME_STRUCTURE, Category.AIGU);
        m.put(ANOMALY, Category.AIGU);
        m.put(AIGU_BASE, Category.AIGU);
        m.put(AIGU_BEAR, Category.AIGU);
        m.put(AIGU_STRIKE, Category.AIGU);
        m.put(AIGU_PULLBACK, Category.AIGU);
        m.put(EXPECT_PEG, Category.VALUATION);
        m.put(EXPECT_REVISION, Category.GROWTH);
        m.put(MARGIN_NET_BUY, Category.SENTIMENT);
        m.put(MARGIN_BAL_RATIO, Category.SENTIMENT);
        m.put(PE_PCTL, Category.VALUATION);
        m.put(REVENUE_SCALE, Category.SCALE);
        m.put(CASH_QUALITY, Category.DEPTH);
        m.put(ASSET_TURNOVER, Category.DEPTH);
        m.put(TRUE_PROFIT, Category.DEPTH);
        m.put(MACD_DIF, Category.TECHNICAL);
        m.put(RSI, Category.TECHNICAL);
        m.put(BOLL_PCT_B, Category.TECHNICAL);
        m.put(BOLL_WIDTH, Category.TECHNICAL);
        // 防御：与 DATA_DEPS 同款覆盖断言 — 新增因子遗漏分类会在自检中 NPE。
        // 显式 throw（理由同上：生产无 -ea 时 assert 失效）。
        if (m.size() != Factor.values().length) {
            throw new IllegalStateException(
                "CATEGORY_MAP 未覆盖全部因子！缺失: " + missingFactorNames2(m));
        }
        return java.util.Collections.unmodifiableMap(m);
    }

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
