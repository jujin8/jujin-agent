package com.jujin.agent.strategy;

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
 * 因子可能因基础数据不足未计算（如刚上市股票 K 线 &lt; 200 根无法算 MACD200_DIF）。
 * 未计算的因子不会出现在 H2 的 {@code factors_json} 中，回测读回后
 * {@link StockFactors#has(Factor)} 返回 {@code false}。
 * 策略层应优先用 {@code has()} 判断存在性再取值：
 * <pre>{@code
 * if (factors.has(Factor.MACD200_DIF)) {
 *     score += w * (factors.get(Factor.MACD200_DIF) - 50);
 * }
 * }</pre>
 */
public enum Factor {

    // ── 估值 (value reads +; momentum reads 0) ──
    PE,          // 市盈率(TTM) 强度: 越高越贵
    PB,          // 市净率 强度: 越高越贵
    PS,          // 市销率 强度: 越高越贵 (Infoway 才有)
    DIVIDEND,    // 股息率 强度: 越高越好 (EPS×30% 估算)

    // ── 质量 (value 轻+, garp +) ──
    ROE,         // 净资产收益率 强度: 越高越好
    GROSS_MARGIN,// 毛利率 强度
    NET_MARGIN,  // 净利率 强度
    STABILITY,   // 盈利稳定性 强度: 越高越稳

    // ── 成长 (garp +; value 0) ──
    EPS_GROWTH,  // 盈利增速 强度
    REV_GROWTH,  // 营收增速 强度

    // ── 财务健康 (value/garp +) ──
    DEBT,        // 负债率 强度: 越高越杠杆(越差)
    CURRENT_RATIO,// 流动比率 强度: 越高越安全

    // ── 价格/交易行为 (momentum +; value −) ──
    MOMENTUM,    // 价格动量(中期收益/趋势) 强度: 越高涨势越强
    PRICE52W,    // 52周价位 强度: 越高越接近52周高
    VOLUME,      // 量能趋势 强度: 越高越放量
    VOL_PRICE_DIV,// 量价背离 强度: 越高价量越反向(价涨量缩=衰竭,价跌量增=吸筹)

    // ── 情绪/资金/板块 (momentum/garp 轻+) ──
    SENTIMENT,   // 新闻情绪 强度: 越高越正面
    FLOW,        // 资金流 强度: 越高主力净流入越多 (近5日方向占比)
    SECTOR_HEAT, // 板块热度 强度: 越高越热

    // ── 艾古理论 (三种哲学均可+) ──
    REVERSAL,      // 反者道之动: |动量−50| 极值 → 反转概率 强度: 越高越可能反转
    ACCUMULATION,  // 庄影吸筹: 缩量窄幅后放量突破 强度: 越高吸筹信号越强
    ROADMAP,       // 路线图阶段: 0=出货, 20=吸筹, 40=试盘, 60=洗盘, 80=主升 强度: 越高阶段越有利
    ROADMAP_PEAK,  // 路线图峰值: 近3月ROADMAP曾达到的最高阶段 强度: 越高越可能已完成主升(高位出货风险)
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

    // ── 规模 (价值型偏好大公司=稳定性, 越大越好) ──
    REVENUE_SCALE,// 营收规模 log10 归一化 强度: 越高规模越大
    ASSET_SCALE,  // 净资产规模 log10 归一化 强度: 越高规模越大

    // ── 深度质量 (12字段补全后新增) ──
    CASH_QUALITY,    // 现金质量 opCFps/eps 强度: 越高利润现金含量越高
    ASSET_TURNOVER,  // 资产周转率 revenue/totalAssets 强度: 越高运营越高效
    EQUITY_MULTIPLIER,// 权益乘数 totalAssets/totalEquity 强度: 越高杠杆越大
    ROA,             // 总资产收益率 netProfit/totalAssets 强度: 越高越好(不被杠杆扭曲)
    TRUE_PROFIT,     // 真实盈利: min(CASH_QUALITY, ROE) 强度: 两高才算高
    SECTOR_EARNINGS, // 个股盈利增速(备用, netProfitYoy): 与 EPS_GROWTH 同源，已合并入GARP策略的EPS_GROWTH权重

    // ── 动量增强 (momentum +) ──
    MOMENTUM_CONFIRMED,// 量价确认动量: MOMENTUM × (1 + (VOLUME-50)/100) 强度: 越高趋势越可靠
    MOMENTUM_ACCEL,    // 动量加速度: 20日动量−60日动量 强度: 越高趋势越加速
    MOMENTUM_LEADERSHIP,// 板块领导: MOMENTUM × SECTOR_HEAT/50 强度: 越高越是板块龙头

    // ── 板块 RS 加速度 (value +, 逆向择时) ──
    SECTOR_RS_ACCEL,   // 板块RS加速度(二阶导): 60→10天RS斜率变化, 越高=板块从冷转暖

    // ── 打板/短线情绪因子 (momentum +, 实时领先) ──
    LIMIT_UP_HEAT,     // 涨停强度: 个股所属行业今日涨停家数占比，0-100
    BREAK_RATE_FEAR,   // 炸板恐惧: 全市场炸板率逆向指标(炸板率越低越好)，0-100
    BOARD_HEIGHT,      // 连板高度: 全市场最高连板强度(2板=20,5板=50,10板=100)
    THEME_ALIGNMENT,   // 题材共识: 个股概念与Top-3主线涨停题材的匹配度，0-100
    MOMENTUM_MOOD_ADJUSTED, // 动量×打板情绪缩放: 炸板率过低→放大动量, 过高→压缩动量

    // ── 技术指标（从 K 线计算，归一化 0-100）──
    MACD_DIF,    // MACD DIF(12,26): DIF/Price [-3%,+3%] → 0-100
    MACD200_DIF, // MACD DIF(12,200): DIF/Price [-3%,+3%] → 0-100
    RSI,         // 14日 RSI (0-100)
    KDJ_K,       // KDJ K 值 (0-100)
    KDJ_D,       // KDJ D 值 (0-100)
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
        /** 仅实时可用 (无历史数据源, precompute 自动跳过) */
        REALTIME_ONLY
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
        var limitUpDerived = java.util.Set.of(DataDep.LIMIT_UP_CACHE);

        // ── 估值 ──
        m.put(PE, klineFund);
        m.put(PB, klineFund);
        m.put(PS, klineFund);
        m.put(DIVIDEND, klineFund);
        // ── 质量 ──
        m.put(ROE, fund);
        m.put(GROSS_MARGIN, fund);
        m.put(NET_MARGIN, fund);
        m.put(STABILITY, fund);
        // ── 成长 ──
        m.put(EPS_GROWTH, fund);
        m.put(REV_GROWTH, fund);
        // ── 财务健康 ──
        m.put(DEBT, fund);
        m.put(CURRENT_RATIO, fund);
        // ── 价格/动量 ──
        m.put(MOMENTUM, kline);
        m.put(PRICE52W, kline);
        m.put(VOLUME, kline);
        m.put(VOL_PRICE_DIV, kline);
        // ── 情绪/资金 ──
        m.put(SENTIMENT, kline);
        m.put(FLOW, kline);
        m.put(SECTOR_HEAT, kline);
        // ── 艾古 ──
        m.put(REVERSAL, kline);
        m.put(ACCUMULATION, kline);
        m.put(ROADMAP, kline);
        m.put(ROADMAP_PEAK, kline);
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
        // ── 规模 ──
        m.put(REVENUE_SCALE, fund);
        m.put(ASSET_SCALE, fund);
        // ── 深度质量 ──
        m.put(CASH_QUALITY, fund);
        m.put(ASSET_TURNOVER, fund);
        m.put(EQUITY_MULTIPLIER, fund);
        m.put(ROA, fund);
        m.put(TRUE_PROFIT, klineFund);
        m.put(SECTOR_EARNINGS, fund);
        // ── 动量增强 ──
        m.put(MOMENTUM_CONFIRMED, kline);
        m.put(MOMENTUM_ACCEL, kline);
        m.put(MOMENTUM_LEADERSHIP, kline);
        // ── 板块 RS ──
        m.put(SECTOR_RS_ACCEL, kline);
        // ── 打板/短线情绪（实时 API，无历史回放）──
        m.put(LIMIT_UP_HEAT, limitUp);
        m.put(BREAK_RATE_FEAR, limitUp);
        m.put(BOARD_HEIGHT, limitUp);
        m.put(THEME_ALIGNMENT, limitUp);
        m.put(MOMENTUM_MOOD_ADJUSTED, limitUpDerived);
        // ── 技术指标 ──
        m.put(MACD_DIF, klineTech);
        m.put(MACD200_DIF, klineTech);
        m.put(RSI, klineTech);
        m.put(KDJ_K, klineTech);
        m.put(KDJ_D, klineTech);
        m.put(BOLL_PCT_B, klineTech);
        m.put(BOLL_WIDTH, klineTech);
        // 防御：确保每个 Factor 枚举值都有 DataDep 注册，防止新增因子遗漏导致 NPE
        assert m.size() == Factor.values().length
            : "DATA_DEPS 未覆盖全部因子！缺失: " + missingFactorNames(m);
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
        m.put(ROE, Category.QUALITY);
        m.put(GROSS_MARGIN, Category.QUALITY);
        m.put(NET_MARGIN, Category.QUALITY);
        m.put(STABILITY, Category.QUALITY);
        m.put(EPS_GROWTH, Category.GROWTH);
        m.put(REV_GROWTH, Category.GROWTH);
        m.put(DEBT, Category.FINANCIAL);
        m.put(CURRENT_RATIO, Category.FINANCIAL);
        m.put(MOMENTUM, Category.MOMENTUM);
        m.put(PRICE52W, Category.MOMENTUM);
        m.put(VOLUME, Category.MOMENTUM);
        m.put(VOL_PRICE_DIV, Category.MOMENTUM);
        m.put(MOMENTUM_CONFIRMED, Category.MOMENTUM);
        m.put(MOMENTUM_ACCEL, Category.MOMENTUM);
        m.put(MOMENTUM_LEADERSHIP, Category.MOMENTUM);
        m.put(SENTIMENT, Category.SENTIMENT);
        m.put(FLOW, Category.SENTIMENT);
        m.put(SECTOR_HEAT, Category.SENTIMENT);
        m.put(REVERSAL, Category.AIGU);
        m.put(ACCUMULATION, Category.AIGU);
        m.put(ROADMAP, Category.AIGU);
        m.put(ROADMAP_PEAK, Category.AIGU);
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
        m.put(SECTOR_RS_ACCEL, Category.MOMENTUM);
        m.put(LIMIT_UP_HEAT, Category.SENTIMENT);
        m.put(BREAK_RATE_FEAR, Category.SENTIMENT);
        m.put(BOARD_HEIGHT, Category.SENTIMENT);
        m.put(THEME_ALIGNMENT, Category.SENTIMENT);
        m.put(MOMENTUM_MOOD_ADJUSTED, Category.MOMENTUM);
        m.put(REVENUE_SCALE, Category.SCALE);
        m.put(ASSET_SCALE, Category.SCALE);
        m.put(CASH_QUALITY, Category.DEPTH);
        m.put(ASSET_TURNOVER, Category.DEPTH);
        m.put(EQUITY_MULTIPLIER, Category.DEPTH);
        m.put(ROA, Category.DEPTH);
        m.put(TRUE_PROFIT, Category.DEPTH);
        m.put(SECTOR_EARNINGS, Category.GROWTH);
        m.put(MACD_DIF, Category.TECHNICAL);
        m.put(MACD200_DIF, Category.TECHNICAL);
        m.put(RSI, Category.TECHNICAL);
        m.put(KDJ_K, Category.TECHNICAL);
        m.put(KDJ_D, Category.TECHNICAL);
        m.put(BOLL_PCT_B, Category.TECHNICAL);
        m.put(BOLL_WIDTH, Category.TECHNICAL);
        return java.util.Collections.unmodifiableMap(m);
    }

    /** 因子强度缺省值(无数据时视为中性)。 */
    public static final double NEUTRAL = 50.0;
}
