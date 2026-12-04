package com.jujin.agent.analysis;

import com.jujin.agent.assess.core.AiguQuantFactorSource;
import com.jujin.agent.assess.core.DiagnosisFreshness;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisStore;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.quant.contract.*;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.factor.TechPrecomputeService;
import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.quant.score.BatchScoreEngine;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.score.RecommendationService;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.backtest.BacktestEngine;
import com.jujin.agent.quant.backtest.BacktestSerializer;
import com.jujin.agent.quant.backtest.KlineMarketDataAccess;
import com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory;
import com.jujin.agent.quant.backtest.ScoringSignalProviderFactory;
import com.jujin.agent.quant.strategy.AiguPlugin;
import com.jujin.agent.quant.strategy.GarpPlugin;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import com.jujin.agent.quant.strategy.ValuePlugin;
import com.jujin.agent.abilities.portfolio.PortfolioPort;
import com.jujin.agent.abilities.portfolio.PortfolioService;
import com.jujin.freeway.ioc.Binder;

/**
 * 量化/诊股核心服务 + 策略插件清单。
 *
 * <p>本块只做"类 → 接口"的直绑（服务自己无状态或有自管状态），不含启动副作用。
 * 策略插件用 contribute 而不是 bind：回测/多策略/批量评分都靠 Extension 驱动，
 * **移除一个策略 = 删掉对应一行**，其它地方自动跟随。
 */
final class QuantWiring {

    void bind(Binder b) {
        // 诊断记忆按账户路由（DiagnosisMemories.forAccount）—— 不再有"全局那一份"。
        b.bind(com.jujin.agent.assess.store.DiagnosisMemories.class)
            .to(com.jujin.agent.assess.store.DiagnosisMemories.class);
        b.bind(com.jujin.agent.assess.store.DiagnosisMemoryStore.class)
            .to(com.jujin.agent.assess.store.FileDiagnosisMemoryStore.class);
        b.bind(DiagnosisStore.class).to(DiagnosisStore.class);
        b.bind(com.jujin.agent.assess.store.DiagnosisStorePort.class)
            .to(DiagnosisStore.class);
        // 节点明细缓存：账户私有，本地落 accounts/<id>/diagnosis/node-cache
        b.bind(com.jujin.agent.assess.store.NodeDetailStore.class)
            .to(com.jujin.agent.assess.store.FileNodeDetailStore.class);
        b.bind(AiguQuantFactorSource.class).to(QuantAiguFactorSource.class);
        // 风格画像经容器级联解析（application.* / env / CLI / config.json 全可见；
        // 旧实现 bind 期走 ConfigBootstrap 快照，与 @Value("${AGENT_INVEST_STYLE:value}") 双源可分叉）
        b.bind(InvestStyle.class).to(c ->
            InvestStyle.of(c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve("AGENT_INVEST_STYLE", "value")));
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        // 批量评分只问"后台忙不忙"（见 quant.contract.BacktestLoadPort）：
        // 装配层是唯一同时知道回测与评分的地方，这条边不该由 score → backtest 承担。
        b.bind(com.jujin.agent.quant.contract.BacktestLoadPort.class)
            .to(c -> () -> c.get(com.jujin.agent.quant.backtest.BacktestJobService.class)
                .runningCount() > 0);
        // 批量评分结果的存储端口：local 默认文件；cloud 用 ObjectBatchScoreRepository 覆盖 primary。
        b.bind(com.jujin.agent.quant.score.BatchScoreRepository.class)
            .to(com.jujin.agent.quant.score.FileBatchScoreRepository.class);
        b.bind(BatchScoringService.class).to(BatchScoringService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        // 艾古选股：把实际买入条件（五条件合取）并入选股输出
        b.bind(AiguSelectionService.class).to(AiguSelectionService.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(BacktestSerializer.class).to(BacktestSerializer.class);
        b.bind(com.jujin.agent.quant.backtest.BacktestResultRepository.class)
            .to(com.jujin.agent.quant.backtest.BacktestSerializer.class);
        b.bind(FactorPrecomputeService.class).to(FactorPrecomputeService.class);
        // 调度器 collect 的 "precompute sync" 通过容器取任务定义；漏绑会让
        // K 线采完后预计算同步静默失败（启动不会报错）。
        b.bind(com.jujin.agent.quant.precompute.PrecomputeTasks.class)
            .to(com.jujin.agent.quant.precompute.PrecomputeTasks.class);
        b.bind(TechPrecomputeService.class).to(TechPrecomputeService.class);
        b.bind(KlineMarketDataAccess.class).to(KlineMarketDataAccess.class);
        b.bind(ScoringSignalProviderFactory.class).to(ScoringSignalProviderFactory.class);
        b.bind(KlineMarketDataAccessFactory.class).to(KlineMarketDataAccessFactory.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(PortfolioPort.class).to(PortfolioService.class);
        b.bind(TopicDataResolver.class).to(TopicDataResolver.class);
        b.bind(StrategyHealthService.class).to(StrategyHealthService.class);

        // ── 策略插件注册 ──
        // 内置四策略（momentum/value/garp/aigu）。移除策略 = 删除对应一行：
        // 回测/多策略/批量评分自动跟随（Extension 驱动），评分展示协议不变。
        var strategies = b.contribute(StrategyPlugin.class);
        strategies.addDeferred(MomentumPlugin.class);
        strategies.addDeferred(ValuePlugin.class);
        strategies.addDeferred(GarpPlugin.class);
        strategies.addDeferred(AiguPlugin.class);
        var strategyMetadata = b.contribute(StrategyMetadata.class);
        strategyMetadata.addDeferred(MomentumPlugin.class);
        strategyMetadata.addDeferred(ValuePlugin.class);
        strategyMetadata.addDeferred(GarpPlugin.class);
        strategyMetadata.addDeferred(AiguPlugin.class);
    }
}
