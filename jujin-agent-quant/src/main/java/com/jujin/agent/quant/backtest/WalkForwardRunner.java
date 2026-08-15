package com.jujin.agent.quant.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Walk-Forward 样本外验证运行器 — 滚动训练/测试窗 + 参数网格搜索 + 过拟合诊断。
 *
 * <p>流程（每个折叠）:
 * <ol>
 *   <li>训练窗: 对每个候选参数跑回测, 按训练期夏普选最优参数</li>
 *   <li>测试窗: 用最优参数跑样本外回测</li>
 * </ol>
 * 汇总: 平均 IS/OOS 夏普、衰减率 Decay = 1 − SR_out/SR_in（&gt;0.7 严重过拟合）、
 * 参数稳定性 S(θ) = 1 − σ(θ)/μ(θ)（跨折叠最优参数是否稳定）。
 *
 * <p>对照 pyfolio 的 In-sample/Out-of-sample 双栏报告形态。
 */
public final class WalkForwardRunner {

    /** 参数值 → 信号源工厂（同一策略不同参数实例）。 */
    public interface ProviderFactory {
        SignalProvider create(double paramValue);
    }

    public record FoldResult(
        LocalDate trainStart, LocalDate trainEnd,
        LocalDate testStart, LocalDate testEnd,
        double bestParam,
        BacktestMetrics train, BacktestMetrics test
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("train", String.format("%s~%s", trainStart, trainEnd));
            m.put("test", String.format("%s~%s", testStart, testEnd));
            m.put("bestParam", bestParam);
            m.put("trainSharpe", train.sharpe());
            m.put("testSharpe", test.sharpe());
            m.put("trainReturn", train.totalReturn());
            m.put("testReturn", test.totalReturn());
            return m;
        }
    }

    public record Result(
        String strategyId,
        List<FoldResult> folds,
        double decay,            // 1 − SR_out/SR_in (>0.7 严重过拟合)
        double paramStability,   // S(θ) = 1 − σ/μ of best params
        double isSharpeMean,
        double oosSharpeMean
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategyId", strategyId);
            m.put("folds", folds.stream().map(FoldResult::toJson).toList());
            m.put("isSharpeMean", Math.round(isSharpeMean * 100) / 100.0);
            m.put("oosSharpeMean", Math.round(oosSharpeMean * 100) / 100.0);
            m.put("decay", Math.round(decay * 100) / 100.0);
            m.put("paramStability", Math.round(paramStability * 100) / 100.0);
            return m;
        }
    }

    /**
     * 运行 walk-forward。
     *
     * @param strategyId   策略标识（结果归因）
     * @param paramValues  候选参数值（网格）
     * @param factory      参数值 → 信号源
     * @param baseConfig   基准配置（费用/初始资金），起止时间按窗口覆盖
     * @param trainDays    训练窗长度（日历日，建议 ≥ 2 个市场周期）
     * @param testDays     测试窗长度（建议训练窗的 1/5~1/10）
     * @param market       市场数据（全程共享）
     */
    public Result run(String strategyId, double[] paramValues, ProviderFactory factory,
                      BacktestConfig baseConfig, int trainDays, int testDays,
                      MarketDataAccess market) {
        return run(strategyId, paramValues, factory, baseConfig, trainDays, testDays,
            market, 1.0, 0.0, false);
    }

    /**
     * 运行 walk-forward（指定组合参数 — 与主回测路径一致，避免 WF 选参与线上执行脱节）。
     *
     * @param singleMaxPct 单票仓位上限（与 {@code PortfolioManagerImpl} 语义一致）
     * @param cashBufferPct 现金缓冲
     * @param contrarian   逆向模式（value 策略为 true）
     */
    public Result run(String strategyId, double[] paramValues, ProviderFactory factory,
                      BacktestConfig baseConfig, int trainDays, int testDays,
                      MarketDataAccess market,
                      double singleMaxPct, double cashBufferPct, boolean contrarian) {
        var folds = new ArrayList<FoldResult>();
        LocalDate d = baseConfig.startDate();
        LocalDate end = baseConfig.endDate();
        while (!d.plusDays(trainDays + testDays - 1).isAfter(end)) {
            var trainStart = d;
            var trainEnd = d.plusDays(trainDays - 1);
            var testStart = trainEnd.plusDays(1);
            var testEnd = testStart.plusDays(testDays - 1).isAfter(end)
                ? end : testStart.plusDays(testDays - 1);

            folds.add(runFold(factory, paramValues, baseConfig, market,
                trainStart, trainEnd, testStart, testEnd,
                singleMaxPct, cashBufferPct, contrarian));
            d = d.plusDays(trainDays + testDays);
        }
        if (folds.isEmpty()) {
            return new Result(strategyId, List.of(), 0, 1, 0, 0);
        }

        double isMean = folds.stream().mapToDouble(f -> f.train().sharpe()).average().orElse(0);
        double oosMean = folds.stream().mapToDouble(f -> f.test().sharpe()).average().orElse(0);
        double decay = isMean > 0 ? 1 - oosMean / isMean : 0;

        // 参数稳定性: 跨折叠最优参数的离散度 S(θ) = 1 − σ/μ
        var bestParams = folds.stream().mapToDouble(FoldResult::bestParam).toArray();
        double meanP = java.util.Arrays.stream(bestParams).average().orElse(0);
        double varP = bestParams.length > 1
            ? java.util.Arrays.stream(bestParams).map(p -> Math.pow(p - meanP, 2)).sum() / (bestParams.length - 1)
            : 0;
        double stability = meanP > 0 ? Math.max(0, 1 - Math.sqrt(varP) / Math.abs(meanP)) : 1;

        return new Result(strategyId, folds, decay, stability, isMean, oosMean);
    }

    private FoldResult runFold(ProviderFactory factory, double[] paramValues, BacktestConfig baseConfig,
                               MarketDataAccess market,
                               LocalDate trainStart, LocalDate trainEnd,
                               LocalDate testStart, LocalDate testEnd,
                               double singleMaxPct, double cashBufferPct, boolean contrarian) {
        // 训练窗: 网格搜索最优参数（每个候选参数独立回测, 各用全新组合实例）
        BacktestMetrics bestTrain = null;
        double bestParam = paramValues[0];
        for (double pv : paramValues) {
            var r = runOnce(factory.create(pv), baseConfig, market, trainStart, trainEnd,
                singleMaxPct, cashBufferPct, contrarian);
            if (bestTrain == null || r.metrics().sharpe() > bestTrain.sharpe()) {
                bestTrain = r.metrics();
                bestParam = pv;
            }
        }
        // 测试窗: 最优参数样本外验证
        var testResult = runOnce(factory.create(bestParam), baseConfig, market, testStart, testEnd,
            singleMaxPct, cashBufferPct, contrarian);
        return new FoldResult(trainStart, trainEnd, testStart, testEnd, bestParam,
            bestTrain != null ? bestTrain : BacktestMetrics.EMPTY, testResult.metrics());
    }

    private BacktestResult runOnce(SignalProvider provider, BacktestConfig baseConfig,
                                   MarketDataAccess market, LocalDate from, LocalDate to,
                                   double singleMaxPct, double cashBufferPct, boolean contrarian) {
        var config = new BacktestConfig(from, to, baseConfig.initialCapital(),
            baseConfig.stampTax(), baseConfig.commission(), baseConfig.slippage(),
            baseConfig.benchmarkCode(), baseConfig.minCommission(), baseConfig.transferFee());
        var portfolio = new PortfolioManagerImpl(config.initialCapital(),
            singleMaxPct, cashBufferPct, contrarian);
        return new BacktestEngine().run(config, provider, market, portfolio);
    }
}
