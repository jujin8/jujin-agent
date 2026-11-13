package com.jujin.agent.quant.contract;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.StockFactors;

import java.util.List;
import java.util.Map;

/**
 * 策略插件契约 — 一个策略的全部知识自包含于此。
 *
 * <p>接入方式：装配层通过 {@code binder.contribute(StrategyPlugin.class).addDeferred(XxxPlugin.class)}
 * 注册（容器自动实例化 + 注入）。消费方 {@code @Inject List<StrategyPlugin>} 查询，
 * 按 {@link #id()} 匹配业务 id（CLI/API 参数即本方法的 id，含别名见 {@link #canonicalId}）。
 *
 * <p>移除策略 = 删除插件类 + 删除注册行，基座（评分管线/回测引擎/CLI）零改动。
 *
 * <p>评分/闸门/后处理职责划分：
 * <ul>
 *   <li>{@link #score} — 因子 → 本策略综合分（默认权重加权，可覆写）</li>
 *   <li>{@link #gate} — 候选池门控（VALUE 质量/规模、MOMENTUM 轻量闸门），默认放行</li>
 *   <li>{@link #postProcess} — 全市场评分后的排序修正（VALUE 行业内标准化），默认无</li>
 *   <li>{@link #createStrategy} — 交易意图层（assess → Intent），基座统一构造</li>
 * </ul>
 */
public interface StrategyPlugin {

    /** 业务 id 别名规范化（CLI/API 兼容: trend→momentum、growth→garp、valuecontrarian→value 等）。 */
    static String canonicalId(String strategyId) {
        return switch (strategyId == null ? "" : strategyId.toLowerCase().strip()) {
            case "value", "valuecontrarian" -> "value";
            case "garp", "growth" -> "garp";
            case "momentum", "mom", "trend" -> "momentum";
            default -> strategyId.toLowerCase().strip();
        };
    }

    // ── 元数据 ──────────────────────────────────────────────

    /** 业务 id（CLI/API 参数值，如 "momentum"）。 */
    String id();

    /** 展示名（如 "动量型"）。 */
    String label();

    /** 描述。 */
    String description();

    /** 建议持仓天数。 */
    int suggestedDays();

    /** 基准指数代码。 */
    String benchmarkCode();

    /** 因子权重 — 评分与磁盘缓存指纹共用（调权重后缓存自动失效）。 */
    Map<Factor, Double> factorWeights();

    /** 评分刷新间隔（交易日）— 统一取自 {@code StrategyParams} 参数表（单一数值来源）。 */
    default int scoreRefreshInterval() {
        return com.jujin.agent.quant.contract.StrategyParams
            .defaultsFor(id()).factor().scoreRefreshInterval();
    }

    /** StockScore 中本策略综合分填充的维度槽位。 */
    ScoreSlot slot();

    // ── 评分 ────────────────────────────────────────────────

    /** 因子 → 本策略综合分。默认权重加权求和，可覆写。 */
    default double score(StockFactors factors) {
        return factors.score(factorWeights());
    }

    /** 是否需要基本面 JSONL 行（gate 上下文的前置查询，VALUE/MOMENTUM 需要）。 */
    default boolean needsFundamentals() {
        return false;
    }

    /** 候选池门控 — 返回 false 排除该股。无数据时默认放行。 */
    default boolean gate(GateContext ctx) {
        return true;
    }

    /** 全市场评分排序后修正（VALUE 行业标准化），默认无。scored 为 (StockScore, 综合分) 列表。 */
    default void postProcess(List<Map.Entry<com.jujin.agent.quant.contract.StockScore, Double>> scored) {}

    // ── 交易意图 ────────────────────────────────────────────

    /** 构造交易策略实例（基座统一入口，替代装配层的 switch 构造）。 */
    TradingStrategy createStrategy();

    /**
     * 用**给定的交易参数**构造策略实例 —— 供回测按次覆盖（如 {@code topN="最多持有几只"}）。
     *
     * <p>默认实现忽略参数、退回插件自带的默认参数：不认识参数的插件（或未来新增的）
     * 语义不变，覆盖能力对它们是空操作，而不是启动失败。
     */
    default TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                           StrategyParams.TimingPolicy timing) {
        return createStrategy();
    }

    // ── 自检 ────────────────────────────────────────────────

    /** 快速自检（秒级，I/O 轻量）— 静态规则 + 数据覆盖度。基座在接入时和 healthz 调用。 */
    default SelfCheckResult quickCheck(SelfCheckContext ctx) {
        var errors = new java.util.ArrayList<String>();
        var weights = factorWeights();
        if (weights == null || weights.isEmpty()) {
            errors.add("factorWeights 为空");
        } else {
            for (Factor f : weights.keySet()) {
                if (f == null) errors.add("factorWeights 含 null 因子键");
            }
        }

        var warnings = new java.util.ArrayList<String>();
        if (ctx.precomputedStore() == null) {
            warnings.add("预计算因子库未配置，回测将无法运行");
            return new SelfCheckResult(errors.isEmpty(), warnings, errors);
        }
        var latest = ctx.latestFactorDate();
        if (latest == null) {
            warnings.add("预计算因子库无任何数据，请先调用 POST /api/precompute/factor");
            return new SelfCheckResult(errors.isEmpty(), warnings, errors);
        }
        // 本策略权重因子的全市场命中率 — 缺失率 > 30% 提示（回测时会实时补算/降级）
        // 技术指标因子(MACD/RSI/BOLL)存在独立的 tech_indicators 表，factors_json 不包含它们
        java.util.Map<String, java.util.Map<String, Double>> allFactors;
        java.util.Map<String, java.util.Map<String, Double>> allTech;
        try {
            allFactors = ctx.precomputedStore().getAllFactorsForDate(latest);
            allTech = ctx.precomputedStore().getAllTechForDate(latest);
        } catch (DataReadException e) {
            // 自检要把"库读不了"明确报出来：旧实现在这里拿到空集，
            // 于是把"读失败"说成"最新因子日无数据"，指向了完全错误的排查方向。
            errors.add("读取预计算因子失败：" + e.getMessage());
            return new SelfCheckResult(false, warnings, errors);
        }
        if (allFactors.isEmpty()) {
            warnings.add("最新因子日 " + latest + " 无因子数据");
            return new SelfCheckResult(errors.isEmpty(), warnings, errors);
        }
        int total = allFactors.size();
        for (Factor f : weights.keySet()) {
            if (f == null) continue;
            boolean isTech = f.dataDeps().contains(Factor.DataDep.TECH_INDICATORS);
            var pool = isTech ? allTech : allFactors;
            long hit = pool.values().stream().filter(m -> m.containsKey(f.name())).count();
            int base = isTech ? allTech.size() : total;
            if (base > 0 && hit * 100L < base * 70L) {
                warnings.add("因子 " + f.name() + " 覆盖不足 (" + hit + "/" + base + ")"
                    + (f.sparseSource()
                        ? "，稀疏源不回测实时补算（权重 0，待历史积累）"
                        : "，回测将实时补算"));
            }
        }
        return new SelfCheckResult(errors.isEmpty(), warnings, errors);
    }

    /**
     * 完整自检 — 当前与 quickCheck 等价（自检实现尚未拆分，重策略可覆写扩展）。
     * 说明：full 模式由 StrategyHealthService 以"不缓存重跑"方式使用；
     * 若未来需要分钟级干跑（跑通回测入口），在此覆写并实现。
     */
    default SelfCheckResult fullCheck(SelfCheckContext ctx) {
        return quickCheck(ctx);
    }
}