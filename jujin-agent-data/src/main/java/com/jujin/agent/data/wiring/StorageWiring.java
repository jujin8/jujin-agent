package com.jujin.agent.data.wiring;

import com.jujin.agent.data.gateway.MarketDataGateway;

import com.jujin.agent.data.gateway.MarketDataGatewayImpl;

import com.jujin.agent.data.service.DataFeed;

import com.jujin.agent.data.account.AlertService;

import com.jujin.agent.data.index.StockInfoEnricher;

import com.jujin.agent.data.index.StockInfoIndex;

import com.jujin.agent.data.account.WatchlistStore;

import com.jujin.agent.data.account.AccountStore;

import com.jujin.agent.storage.StoragePaths;

import com.jujin.agent.storage.db.AdjFactorStore;
import com.jujin.agent.storage.db.FinDataStore;
import com.jujin.agent.storage.db.KlineStore;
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
        // 首次启动时：新目录不存在但旧目录有数据 → 建符号链接让旧数据可见。
        // **失败就抛**：原实现会静默把注入的 homeDir 换成旧目录，而 StoragePaths.home() 的
        // 二十多处直接调用仍指向新目录 —— 同一次启动里两个私有根并存，比启动失败难查得多。
        if (Files.notExists(homeDir) && Files.isDirectory(legacyDir)) {
            try {
                Files.createSymbolicLink(homeDir, legacyDir);
            } catch (Exception e) {
                throw new IllegalStateException("发现旧私有根 " + legacyDir
                    + "，但创建链接 " + homeDir + " 失败（" + e.getMessage()
                    + "）。请手动 mv " + legacyDir + " " + homeDir + " 后重试", e);
            }
        }

        // DbModule 由 SPI 自动加载 (META-INF/services/...ModuleEx)
        // H2 默认配置在 AgentConfigLoader 中提供（内嵌最低优先级默认值）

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
        // ── 公开库：用 freeway 自己的多库机制（NamedDatabase + DatabaseRegistry）──
        // `fundamental` 是 freeway 主库（freeway.db.url 指向它），故不重复贡献。
        for (String dbFile : StoragePaths.PUBLIC_DBS) {
            String key = com.jujin.agent.storage.db.PublicDatabases.shortName(dbFile);
            if (StoragePaths.DB_FUNDAMENTAL.equals(dbFile)) continue;   // = primary
            var file = StoragePaths.dataDbFile(dbFile);
            var pool = com.jujin.freeway.db.PoolConfig.defaults(
                    StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, "")
                .withMaxSize(8).withMinIdle(1)
                .withConnectionTimeout(java.time.Duration.ofSeconds(30));
            var db = com.jujin.freeway.db.Database.create(pool);
            b.contribute(com.jujin.freeway.db.NamedDatabase.class)
                .add(new com.jujin.freeway.db.NamedDatabase(key, db));
        }
        b.bind(com.jujin.agent.storage.db.PublicDatabases.class)
            .to(com.jujin.agent.storage.db.PublicDatabases.class);
        b.bind(com.jujin.agent.storage.db.MarketDatabase.class)
            .to(c -> new com.jujin.agent.storage.db.MarketDatabase(c));
        b.bind(com.jujin.agent.storage.db.MarketDailyStore.class)
            .to(c -> new com.jujin.agent.storage.db.MarketDailyStore(
                c.get(com.jujin.agent.storage.db.MarketDatabase.class).db(),
                // **必须传 QuoteBars**：只传库时 loadDay 的 barsStore 为 null，
                // NPE 被 catch 成 debug → 读取恒为空 → 回测报"缺少快照数据"
                c.get(com.jujin.agent.storage.db.QuoteBars.class)));
        b.bind(com.jujin.agent.storage.db.DataL0Check.class)
            .to(com.jujin.agent.storage.db.DataL0Check.class);
        b.bind(com.jujin.agent.storage.db.PayloadStore.class)
            .to(com.jujin.agent.storage.db.PayloadStore.class);
        b.bind(com.jujin.agent.storage.db.QuoteBars.class)
            .to(com.jujin.agent.storage.db.QuoteBars.class);
        b.bind(KlineStore.class).to(KlineStore.class);
        // 读端口 → 实现：quant 的因子/回测只依赖端口，换实现时改这一行即可
        b.bind(com.jujin.agent.storage.port.KlineReadPort.class)
            .to(c -> c.get(KlineStore.class));
        b.bind(com.jujin.agent.storage.port.MarketSnapshotPort.class)
            .to(c -> c.get(com.jujin.agent.storage.db.MarketDailyStore.class));
        b.bind(AdjFactorStore.class).to(AdjFactorStore.class);
        b.bind(com.jujin.agent.storage.port.AdjFactorPort.class).to(c -> c.get(AdjFactorStore.class));
        // 会话事件流 + 三态（exists/visible/live）
        b.bind(com.jujin.agent.data.session.SessionStore.class)
            .to(com.jujin.agent.data.session.SessionStore.class);
        // 归因埋点：node_attribution / decision_ledger（DAG 拦截器与诊断落库写）
        b.bind(com.jujin.agent.storage.db.AttributionStore.class)
            .to(com.jujin.agent.storage.db.AttributionStore.class);
        // 决策账本的**读**端口（PM 履历）：同一个实现，另一个消费者 —— 写端口保持"只写"的契约
        b.bind(com.jujin.agent.storage.port.DecisionHistoryPort.class)
            .to(com.jujin.agent.storage.db.AttributionStore.class);
        b.bind(com.jujin.agent.storage.port.AttributionPort.class)
            .to(c -> c.get(com.jujin.agent.storage.db.AttributionStore.class));
        // 账户目录先于依赖它的 store 注册（WatchlistStore 注入 AccountStore 定数据分区）
        b.bind(AccountStore.class).to(AccountStore.class);
        b.bind(WatchlistStore.class).to(WatchlistStore.class);
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(DataFeed.class);
        b.bind(MarketDataGateway.class).to(MarketDataGatewayImpl.class);
    }
}
