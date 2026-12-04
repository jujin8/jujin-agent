package com.jujin.agent.quant.factor;


/**
 * 单个因子的计算器 —— 因子的公式与它的元数据写在 {@link Factor} 的同一个常量声明里。
 *
 * <p><b>为什么要有这个接口</b>：此前"新增一个因子"要同时改枚举声明、取数依赖、
 * 分类映射，以及 {@code FactorEngine.computeWithData} 里一段平铺的 {@code f.put(...)}。
 * 公式与声明分离，漏写公式不会编译报错，只会让因子静默不产出。把公式收进枚举常量后，
 * 新增因子 = 改 {@link Factor} 的一行声明，{@link FactorCalculatorCoverageTest}
 * 兜底"每个因子都真的有计算器"。
 *
 * <p>入参 {@link FactorContext} 提供截至某日的全部窗口输入（K 线数组、窗口统计、
 * 基本面、三路缓存、基准指数），派生子计算在上下文里记忆化，保证每个因子单独成公式
 * 的同时不会把同一份扫描重复 N 遍。
 */
@FunctionalInterface
public interface FactorCalc {

    /**
     * 计算因子强度。
     *
     * @return 0-100 的强度；{@code null} 表示本次输入不满足该因子的计算条件
     *         （数据不足 / 前提不成立），该因子<b>不写入</b>结果 —— 不是中性 50，也不是 0
     */
    Double calc(FactorContext ctx);

    /**
     * 由 {@link TechPrecomputeService} 独立计算、{@link FactorEngine} 不产出的因子。
     *
     * <p>只允许声明了 {@link Factor.DataDep#TECH_INDICATORS} 的技术指标使用；
     * 覆盖率测试会拒绝其它因子借用这个占位计算器。
     */
    FactorCalc EXTERNAL = ctx -> null;
}
