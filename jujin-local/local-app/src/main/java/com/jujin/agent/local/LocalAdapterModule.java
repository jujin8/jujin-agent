package com.jujin.agent.local;

import com.jujin.agent.local.market.collect.MarketCollectionTasks;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.local.storage.db.DataL0Check;
import com.jujin.agent.local.storage.db.FileJobStore;
import com.jujin.agent.local.adapters.assess.FileDiagnosisMemoryStore;
import com.jujin.agent.local.adapters.assess.FileDiagnosisStore;
import com.jujin.agent.local.adapters.assess.FileNodeDetailStore;
import com.jujin.agent.local.adapters.market.FileEventBackfillStateStore;
import com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository;
import com.jujin.agent.local.adapters.profile.UserProfileStore;
import com.jujin.agent.local.adapters.quant.FileBacktestResultRepository;
import com.jujin.agent.local.adapters.quant.FilePortfolioRepository;
import com.jujin.agent.local.adapters.quant.FileRecommendationStore;
import com.jujin.agent.local.adapters.quant.FileSectorHistory;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.local.adapters.search.FileSiteRepository;
import com.jujin.agent.local.adapters.quant.FileBatchScoreRepository;
import com.jujin.agent.local.storage.db.FileRunStore;
import com.jujin.agent.local.storage.maintenance.FactorArchiveMaintenance;
import com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort;
import com.jujin.agent.local.storage.maintenance.RetentionSweep;
import com.jujin.agent.storage.maintenance.RetentionSweepPort;
import com.jujin.agent.storage.port.DataQualityPort;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.ModuleEx;

/** local shell 专属 adapter 绑定；共享 engine-composition 不直接认识 SQLite/文件实现。 */
public final class LocalAdapterModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(MarketCollectionPort.class).to(MarketCollectionTasks.class);
        b.bind(RetentionSweepPort.class).to(RetentionSweep.class);
        b.bind(FactorArchiveMaintenancePort.class).to(FactorArchiveMaintenance.class);
        b.bind(RunStore.class).to(FileRunStore.class);
        b.bind(JobStore.class).to(FileJobStore.class);
        b.bind(DataQualityPort.class).to(DataL0Check.class);
        b.bind(com.jujin.agent.assess.store.NodeDetailStore.class).to(FileNodeDetailStore.class);
        b.bind(com.jujin.agent.assess.store.DiagnosisMemoryStore.class)
            .to(FileDiagnosisMemoryStore.class);
        b.bind(com.jujin.agent.assess.store.DiagnosisStorePort.class)
            .to(FileDiagnosisStore.class);
        b.bind(com.jujin.agent.account.profile.UserProfilePort.class)
            .to(UserProfileStore.class);
        b.bind(com.jujin.agent.quant.score.BatchScoreRepository.class)
            .to(FileBatchScoreRepository.class);
        b.contribute(RuntimeHook.class).addDeferred(
            com.jujin.agent.local.storage.content.ContentLegacyMigrationHook.class);
        b.bind(com.jujin.agent.content.search.SiteRepository.class).id("file")
            .to(FileSiteRepository.class).primary();
        b.bind(com.jujin.agent.storage.memory.AgentMemoryRepository.class).id("file")
            .to(FileAgentMemoryRepository.class).primary();
        b.bind(com.jujin.agent.market.collect.EventBackfillStateStore.class).id("file")
            .to(FileEventBackfillStateStore.class).primary();
        b.bind(com.jujin.agent.quant.portfolio.PortfolioRepository.class).id("file")
            .to(FilePortfolioRepository.class).primary();
        b.bind(com.jujin.agent.quant.backtest.BacktestResultRepository.class).id("file")
            .to(FileBacktestResultRepository.class).primary();
        b.bind(com.jujin.agent.quant.score.RecommendationStore.class).id("file")
            .to(FileRecommendationStore.class).primary();
        b.bind(com.jujin.agent.quant.factor.SectorHistoryPort.class).id("file")
            .to(FileSectorHistory.class).primary();
        b.bind(com.jujin.agent.session.SessionRepository.class).id("file")
            .to(FileSessionRepository.class).primary();
    }
}
