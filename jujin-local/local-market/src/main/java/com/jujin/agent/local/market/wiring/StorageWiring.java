package com.jujin.agent.local.market.wiring;

import com.jujin.agent.market.port.MarketDataGateway;

import com.jujin.agent.local.market.gateway.MarketDataGatewayImpl;

import com.jujin.agent.market.source.MarketDataFeed;

import com.jujin.agent.account.service.AlertService;

import com.jujin.agent.local.market.index.StockInfoEnricher;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.local.storage.account.WatchlistStore;

import com.jujin.agent.local.storage.account.AccountStore;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.FinDataStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.freeway.ioc.Binder;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 数据根与库 —— 进程启动时第一条与磁盘打交道的路径。
 *
 * <p>这里定义的是**数据布局**：私有根 {@code homeDir}（不可丢）与公开数据根
 * {@code dataDir}（可重建）分开绑成两个具名 {@code Path}，让"程序只读 /
 * 公开可重建 / 私有不可丢"这条三层纪律在文件系统上看得见，而不只是代码约定。
 *
 * <p>四个非主库以 {@code NamedDatabase} 贡献进框架 registry，消费方统一
 * {@code registry.get("quote")} —— 此前自建过一套"池 map + 自己的迁移账本"，
 * 那是与框架并行的第二套机制。
 */
final class StorageWiring {

    void bind(Binder b) {
        var homeDir = StoragePaths.home();
        var legacyDir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        // 旧私有根不再自动建符号链接：两个路径同时活着，会让 StoragePaths.home()
        // 的直接调用与实际注入的 home 指向不同目录。发现旧根就直接失败，要求先手动迁移。
        if (Files.notExists(homeDir) && Files.isDirectory(legacyDir)) {
            throw new IllegalStateException("发现旧私有根 " + legacyDir
                + "；已停止自动链接。请先手动迁移：mv " + legacyDir + " " + homeDir
                + "，确认数据可见后再启动");
        }

        // DbModule 由 SPI 自动加载 (META-INF/services/...ModuleEx)
        // SQLite 默认配置在 AgentConfigLoader 中提供（内嵌最低优先级默认值）

        // freeway 1.5.0 移除了 Binding.to(T instance)；预构建实例改用 provider 绑定
        // （默认 SINGLETON，只创建一次，与原语义等价）。
        final var boundHomeDir = homeDir;
        b.bind(Path.class).id("homeDir").to(c -> boundHomeDir);
        // **公开数据根**：行情/新闻/板块/两融/估值等 store 用它。
        b.bind(Path.class).id("dataDir").to(c -> StoragePaths.data());
        b.bind(FinDataStore.class).to(FinDataStore.class);
        b.bind(com.jujin.agent.storage.port.FundamentalPort.class).to(c -> c.get(FinDataStore.class));
        b.bind(com.jujin.agent.storage.port.FundamentalStorePort.class).to(c -> c.get(FinDataStore.class));
        // 快照库：lazy provider（首次使用才建池；配置读框架级联 — 见 MarketDatabase）
        // provider 形态：freeway 不把 Container 作为可注入类型 — 它只作为
        // provider lambda 的参数出现（与框架 DbModule 同款）。
        // ── 公开库：用 freeway 自己的多库机制（NamedDatabase + DatabaseCatalog）──
        // `reference` 是 freeway 主库（freeway.db.url 指向它），故不重复贡献；
        // 只贡献 quote / factor 两个命名库（四库布局 = account + quote + reference + factor）。
        for (String dbFile : StoragePaths.PUBLIC_DBS) {
            String key = com.jujin.agent.local.storage.db.PublicDatabases.shortName(dbFile);
            if (StoragePaths.DB_REFERENCE.equals(dbFile)) continue;   // = primary
            var file = StoragePaths.dataDbFile(dbFile);
            var pool = com.jujin.freeway.db.PoolConfig.defaults(
                    StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, "")
                .withMaxSize(8).withMinIdle(1)
                .withConnectionTimeout(java.time.Duration.ofSeconds(30));
            var db = com.jujin.freeway.db.Database.create(pool);
            b.contribute(com.jujin.freeway.db.NamedDatabase.class)
                .add(new com.jujin.freeway.db.NamedDatabase(key, db));
        }
        b.bind(com.jujin.agent.local.storage.db.PublicDatabases.class)
            .to(com.jujin.agent.local.storage.db.PublicDatabases.class);
        b.bind(com.jujin.agent.storage.port.CaliberPort.class)
            .to(com.jujin.agent.local.storage.db.PublicDatabases.class);
        b.bind(com.jujin.agent.local.storage.db.MarketDatabase.class)
            .to(c -> new com.jujin.agent.local.storage.db.MarketDatabase(c));
        b.bind(com.jujin.agent.local.storage.db.MarketDailyStore.class)
            .to(c -> new com.jujin.agent.local.storage.db.MarketDailyStore(
                c.get(com.jujin.agent.local.storage.db.MarketDatabase.class).db(),
                // **必须传 QuoteBars**：只传库时 loadDay 的 barsStore 为 null，
                // NPE 被 catch 成 debug → 读取恒为空 → 回测报"缺少快照数据"
                c.get(com.jujin.agent.local.storage.db.QuoteBars.class)));
        b.bind(com.jujin.agent.local.storage.db.DataL0Check.class)
            .to(com.jujin.agent.local.storage.db.DataL0Check.class);
        b.bind(com.jujin.agent.local.storage.db.PayloadStore.class)
            .to(com.jujin.agent.local.storage.db.PayloadStore.class);
        b.bind(com.jujin.agent.storage.port.EventCoveragePort.class)
            .to(c -> c.get(com.jujin.agent.local.storage.db.PayloadStore.class));
        // 调度器 cleanup 通过容器取清理任务；漏绑会让每日清理静默失败。
        b.bind(com.jujin.agent.local.storage.maintenance.RetentionSweep.class)
            .to(com.jujin.agent.local.storage.maintenance.RetentionSweep.class);
        b.bind(com.jujin.agent.local.storage.db.QuoteBars.class)
            .to(com.jujin.agent.local.storage.db.QuoteBars.class);
        b.bind(KlineStore.class).to(KlineStore.class);
        b.bind(com.jujin.agent.storage.port.KlineWritePort.class)
            .to(c -> c.get(KlineStore.class));
        // 读端口 → 实现：quant 的因子/回测只依赖端口，换实现时改这一行即可
        b.bind(com.jujin.agent.storage.port.KlineReadPort.class)
            .to(c -> c.get(KlineStore.class));
        // 体检端口（断点/指数覆盖）与读端口同一个实现，但形状分开：取数与运维不是一件事
        b.bind(com.jujin.agent.storage.port.KlineMaintenancePort.class)
            .to(c -> c.get(KlineStore.class));
        // 长任务记录（RunStore → FileRunStore）在 RuntimeWiring 绑定：它不是行情数据，
        // 而是运行时基础设施，市场模块没理由认识它
        // 公开库覆盖度：按产品口径（QUOTE/FUNDAMENTAL/…）而不是表名
        b.bind(com.jujin.agent.storage.port.DataCoveragePort.class)
            .to(com.jujin.agent.local.storage.db.PublicDataCoverage.class);
        b.bind(com.jujin.agent.storage.port.MarketSnapshotPort.class)
            .to(c -> c.get(com.jujin.agent.local.storage.db.MarketDailyStore.class));
        b.bind(AdjFactorStore.class).to(AdjFactorStore.class);
        b.bind(com.jujin.agent.storage.port.AdjFactorPort.class).to(c -> c.get(AdjFactorStore.class));
        b.bind(com.jujin.agent.storage.port.AdjFactorWritePort.class)
            .to(c -> c.get(AdjFactorStore.class));
        // 会话事件流已切到独立模块 jujin-agent-session（SessionModule），data 不再认识它
        // 决策账本/归因（AttributionStore + 两个端口）已切到 jujin-agent-ledger：LedgerWiring
        // local SQLite 账户库实现（cloud 在 AgentCloudModule 覆盖为 Postgres）
        b.bind(com.jujin.agent.local.storage.db.AccountDatabases.class)
            .to(com.jujin.agent.local.storage.db.AccountDatabases.class);
        // local 文件对象存储（cloud 绑定自己的对象存储实现）
        b.bind(com.jujin.agent.local.storage.object.FileObjectStorage.class)
            .to(com.jujin.agent.local.storage.object.FileObjectStorage.class);
        b.bind(com.jujin.agent.storage.object.ObjectStoragePort.class)
            .to(c -> c.get(com.jujin.agent.local.storage.object.FileObjectStorage.class));
        // 账户元数据先注册；WatchlistStore 已改为显式 accountId，不再注入 AccountStore
        b.bind(AccountStore.class).to(AccountStore.class);
        b.bind(com.jujin.agent.storage.port.AccountDatabasePort.class)
            .to(c -> c.get(com.jujin.agent.local.storage.db.AccountDatabases.class));
        b.bind(WatchlistStore.class).to(WatchlistStore.class);
        b.bind(WatchlistPort.class).to(WatchlistStore.class);
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(com.jujin.agent.market.port.StockCatalogPort.class)
            .to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        // 行业/概念反向索引：选股工具按板块筛选的读取端口
        b.bind(com.jujin.agent.local.market.index.StockClassificationIndex.class)
            .to(com.jujin.agent.local.market.index.StockClassificationIndex.class);
        b.bind(com.jujin.agent.storage.port.StockClassificationPort.class)
            .to(c -> c.get(com.jujin.agent.local.market.index.StockClassificationIndex.class));
        // 板块强度/涨跌分布：区间表现由 daily_universe 快照一次算出
        b.bind(com.jujin.agent.market.service.SectorPerformanceService.class)
            .to(com.jujin.agent.market.service.SectorPerformanceService.class);
        b.bind(com.jujin.agent.storage.port.SectorPerfPort.class)
            .to(c -> c.get(com.jujin.agent.market.service.SectorPerformanceService.class));
        // 市值加权：估值表 totalMcap 一次读出全市场
        b.bind(com.jujin.agent.local.market.service.MarketCapService.class)
            .to(com.jujin.agent.local.market.service.MarketCapService.class);
        b.bind(com.jujin.agent.storage.port.MarketCapPort.class)
            .to(c -> c.get(com.jujin.agent.local.market.service.MarketCapService.class));
        // 全市场估值快照（PE/PB/PS/市值）：行业估值中位数与个股对比
        b.bind(com.jujin.agent.local.market.service.ValuationSnapshotService.class)
            .to(com.jujin.agent.local.market.service.ValuationSnapshotService.class);
        b.bind(com.jujin.agent.storage.port.ValuationSnapshotPort.class)
            .to(c -> c.get(com.jujin.agent.local.market.service.ValuationSnapshotService.class));
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(com.jujin.agent.account.port.AlertStorePort.class)
            .to(com.jujin.agent.local.storage.account.FileAlertStore.class);
        b.bind(MarketDataFeed.class).to(MarketDataFeed.class);
        // 行情写库唯一入口：归一化 + CN-only + KlineStore 写入
        b.bind(com.jujin.agent.local.market.normalize.MarketBarIngestor.class)
            .to(com.jujin.agent.local.market.normalize.MarketBarIngestor.class);
        b.bind(MarketDataGateway.class).to(MarketDataGatewayImpl.class);
    }
}
