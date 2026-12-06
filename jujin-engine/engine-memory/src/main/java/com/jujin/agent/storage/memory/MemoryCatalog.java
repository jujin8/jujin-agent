package com.jujin.agent.storage.memory;

import com.jujin.agent.storage.StoragePaths;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 状态归属的**唯一账本** —— 每一处落盘状态都在这儿回答"属于谁"。
 *
 * <h2>为什么是登记表而不是一个 Memory 接口</h2>
 * 目标结构原本设想"一个门面 + 四个作用域枚举"。做完清点才发现：真正缺的不是读写入口
 * （读写本来就各有各的 store），而是**没人回答过'这个状态属于谁'**。
 * 于是本轮只做账本：{@link MemoryScope} 定判据，本类逐条登记现状与应为，
 * 一致性由 {@code MemoryCatalogTest} 在 {@code mvn verify} 时检查。
 *
 * <p>不做通用门面的理由：把四种作用域的读写强行收成一个接口，等于要求所有 store 都长成
 * 键值对 —— 而它们有的是 JSON 文档（记忆）、有的是 SQLite 表（账本）、有的是目录树（会话）。
 * 形式统一了，语义反而丢了。**要收口的是归属，不是 API。**
 *
 * <h2>清点结果（2026-11-11）</h2>
 * 诊断记忆 / 诊断历史+索引 / 预警 / 分析师缓存 / 节点明细缓存都已分区到
 * `accounts/<id>/`，旧位置降级为 `legacy.*`（只服务一次性迁移）。此前它们会串味：
 * <ul>
 *   <li>{@code diagnosis.memory}：完全无账户维度，A 账户的诊断会成为 B 的"上次经验"；</li>
 *   <li>{@code diagnosis.history}：写入带 accountId，**读取不带** —— 读回谁的最新诊断取决于落盘顺序；</li>
 *   <li>{@code alerts}：单一全局 JSON，与账户无关（多账户下"我的预警"其实是大家的）。</li>
 * </ul>
 * scope 一栏写的是"应该"；{@code risk} 一栏只在"应该"与"现状"不一致时才有值，
 * 现在为空 —— 修好一条就清一条（{@code MemoryCatalogTest} 会盯着）。
 */
public final class MemoryCatalog {

    private MemoryCatalog() {}

    /** 全部已登记的状态（顺序即文档顺序：先按作用域，再按路径）。 */
    public static final List<MemoryDomain> ALL = List.of(

        // ── ACCOUNT：跨会话、属于某个账户 ──────────────────────────
        new MemoryDomain("sessions", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/sessions", "session",
            "按账户与会话保留；事件流超阈值时删增量", null),
        new MemoryDomain("watchlist", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/watchlist", "account",
            "用户显式增删", null),
        new MemoryDomain("portfolio", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/portfolio.json", "abilities",
            "用户显式交易", null),
        new MemoryDomain("user-profile", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/profile.json", "abilities",
            "用户重新引导时覆盖", null),
        new MemoryDomain("accounts.dir", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR, "account",
            "账户目录树：每个账户一个子目录", null),
        new MemoryDomain("accounts.index", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_FILE, "account",
            "账户增删时重写", null),
        new MemoryDomain("decision-ledger", MemoryScope.ACCOUNT,
            "accounts/{id}/*.db#decision_ledger", "ledger",
            "只增不改（回填改写自身的收益列）", null),

        // ── ACCOUNT：三处串味已于 2026-11-11 分区 ─────────────────
        // 诊断记忆/历史/预警都在 accounts/{id}/ 下；旧位置降级为 legacy.*，只服务迁移。
        new MemoryDomain("diagnosis.memory", MemoryScope.ACCOUNT,
            "accounts/{id}/diagnosis/memory", "assess",
            "按条目 TTL 与条数上限淘汰", null),
        new MemoryDomain("diagnosis.history", MemoryScope.ACCOUNT,
            "accounts/{id}/diagnosis/history", "assess",
            "按日期分文件保留", null),
        new MemoryDomain("diagnosis.index", MemoryScope.ACCOUNT,
            "accounts/{id}/diagnosis/index", "assess",
            "随 history 更新", null),
        new MemoryDomain("alerts", MemoryScope.ACCOUNT,
            "accounts/{id}/alerts.json", "account",
            "触发后自动移除", null),
        new MemoryDomain("reports", MemoryScope.ACCOUNT,
            "accounts/{id}/reports", "content",
            "Markdown/HTML 正文在对象存储；索引元数据在账户库 report_index", null),
        new MemoryDomain("documents", MemoryScope.ACCOUNT,
            "accounts/{id}/documents", "content",
            "抽取正文在对象存储；索引元数据落账户库 document_index", null),
        new MemoryDomain("inbox", MemoryScope.ACCOUNT,
            "accounts/{id}/inbox", "content",
            "用户投喂文件；对象存储桶 accounts，键 <id>/inbox/<name>", null),
        new MemoryDomain("agent-memory", MemoryScope.ACCOUNT,
            "accounts/{id}/agent-memory", "storage",
            "条数上限 " + AgentMemoryStore.MAX_ENTRIES + "，超限按更新时间淘汰最旧；条目含 scope/symbol/observedAt/expiresAt，过期不注入；用户可显式删除", null),

        // ── PUBLIC：与谁在用无关 ─────────────────────────────────
        new MemoryDomain("market.quote-db", MemoryScope.PUBLIC, StoragePaths.DB_QUOTE, "storage",
            "行情采集覆盖写", null),
        // 四库布局：原 fundamental / event / snapshot 合并为一个 reference.db，
        // 归属也合并成一条（三个同名路径的 domain 会让 ofPath 的语义含糊）。
        new MemoryDomain("market.reference-db", MemoryScope.PUBLIC, StoragePaths.DB_REFERENCE, "storage",
            "参考数据：财报 fin_data + 事件 news/announcements + 快照 valuation/margin/fundflow/"
                + "consensus/sector_*（原 fundamental/event/snapshot 三库合并）", null),
        new MemoryDomain("market.factor-db", MemoryScope.PUBLIC, StoragePaths.DB_FACTOR, "storage",
            "预计算覆盖写", null),
        new MemoryDomain("market.kline", MemoryScope.PUBLIC, StoragePaths.MARKET_KLINE, "market",
            "按日期累积", null),
        new MemoryDomain("market.sectors", MemoryScope.PUBLIC, StoragePaths.MARKET_SECTORS, "market",
            "按快照日期累积", null),
        new MemoryDomain("market.stock-info", MemoryScope.PUBLIC, StoragePaths.MARKET_STOCK_INFO, "market",
            "覆盖写", null),
        new MemoryDomain("market.stocks", MemoryScope.PUBLIC, StoragePaths.MARKET_STOCKS, "market",
            "覆盖写", null),
        // 缓存：分析师 prompt 会注入账户记忆/心法，节点明细是账户诊断内容 —— 必须按账户隔离。
        new MemoryDomain("diagnosis.analyst-cache", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/diagnosis/analyst-cache", "assess",
            "按 (账户,标的,角色,日期,风格,模型) 键覆盖；过期由 TTL 决定", null),
        new MemoryDomain("diagnosis.node-cache", MemoryScope.ACCOUNT,
            StoragePaths.ACCOUNTS_DIR + "/{id}/diagnosis/node-cache", "assess",
            "按 (账户,标的,风格,模式,日期) 键覆盖", null),

        // ── INSTANCE：本机运行态，重启可重建，多机不共享 ─────────────
        new MemoryDomain("runtime.runs", MemoryScope.INSTANCE, StoragePaths.RUNTIME_RUNS, "storage",
            "启动时把残留非终态改写成 INTERRUPTED", null),
        new MemoryDomain("runtime.jobs", MemoryScope.INSTANCE, StoragePaths.RUNTIME_JOBS, "storage",
            "14 天 TTL；启动时把残留 RUNNING 改写成 INTERRUPTED", null),
        new MemoryDomain("runtime.checkpoint", MemoryScope.INSTANCE, StoragePaths.RUNTIME_CHECKPOINT, "storage",
            "按需重写", null),
        new MemoryDomain("runtime.backfill-progress", MemoryScope.INSTANCE, StoragePaths.RUNTIME_BACKFILL,
            "judgment", "每轮回填后重写", null),
        new MemoryDomain("runtime.pid", MemoryScope.INSTANCE, StoragePaths.RUNTIME_PID, "app",
            "启动写、退出清", null),
        new MemoryDomain("outputs.extract", MemoryScope.INSTANCE, StoragePaths.OUTPUTS_EXTRACT, "content",
            "人工清理", null),
        new MemoryDomain("outputs.backtest", MemoryScope.INSTANCE, StoragePaths.OUTPUTS_BACKTEST, "quant",
            "人工清理", null),
        new MemoryDomain("outputs.batch", MemoryScope.INSTANCE, StoragePaths.OUTPUTS_BATCH, "abilities",
            "人工清理", null),
        new MemoryDomain("outputs.reports", MemoryScope.INSTANCE, StoragePaths.OUTPUTS_REPORTS, "content",
            "人工清理", null),
        new MemoryDomain("logs", MemoryScope.INSTANCE, StoragePaths.LOGS, "app",
            "按大小轮转", null),
        new MemoryDomain("config", MemoryScope.INSTANCE, StoragePaths.CONFIG, "app",
            "用户/安装时写", null),
        // 遗留位置：只服务于"首次访问把旧文件搬进 local 账户"那一次迁移，之后不再写。
        new MemoryDomain("legacy.diagnosis-memory", MemoryScope.ACCOUNT,
            StoragePaths.STORE_DIAGNOSIS_MEMORY, "assess", "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.diagnosis-history", MemoryScope.ACCOUNT,
            StoragePaths.STORE_DIAGNOSIS_HISTORY, "assess", "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.diagnosis-index", MemoryScope.ACCOUNT,
            StoragePaths.STORE_DIAGNOSIS_INDEX, "assess", "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.diagnosis-analyst-cache", MemoryScope.ACCOUNT,
            StoragePaths.STORE_DIAGNOSIS_ANALYST_CACHE, "assess", "旧全局缓存；迁移后不再写（只读）", null),
        new MemoryDomain("legacy.diagnosis-node-cache", MemoryScope.ACCOUNT,
            StoragePaths.STORE_DIAGNOSIS_NODE_CACHE, "assess", "旧全局缓存；迁移后不再写（只读）", null),
        new MemoryDomain("legacy.alerts", MemoryScope.ACCOUNT,
            StoragePaths.STORE_ALERTS, "account", "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.watchlist", MemoryScope.ACCOUNT, StoragePaths.STORE_WATCHLIST, "account",
            "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.profiles", MemoryScope.ACCOUNT, StoragePaths.STORE_PROFILES, "abilities",
            "迁移后不再写（只读）", null),
        new MemoryDomain("legacy.portfolio", MemoryScope.ACCOUNT, StoragePaths.STORE_PORTFOLIO, "abilities",
            "迁移后不再写（只读）", null)
    );

    private static final Map<String, MemoryDomain> BY_PATH = index();

    private static Map<String, MemoryDomain> index() {
        var m = new LinkedHashMap<String, MemoryDomain>();
        for (var d : ALL) {
            var prev = m.putIfAbsent(d.path(), d);
            if (prev != null) {
                throw new IllegalStateException(
                    "路径 '" + d.path() + "' 被两处状态共用：" + prev.name() + " / " + d.name()
                        + " —— 同一份磁盘位置不该有两个归属");
            }
        }
        return Map.copyOf(m);
    }

    /** 按物理路径查归属（未登记返回空 —— 调用方据此判断"这个位置还没回答归属"）。 */
    public static Optional<MemoryDomain> ofPath(String path) {
        return Optional.ofNullable(BY_PATH.get(path));
    }

    /** 某作用域下的全部状态。 */
    public static List<MemoryDomain> ofScope(MemoryScope scope) {
        return ALL.stream().filter(d -> d.scope() == scope).toList();
    }

    /** 已登记但归属与现状不一致的（{@code risk} 非空）。 */
    public static List<MemoryDomain> withRisk() {
        return ALL.stream().filter(MemoryDomain::hasRisk).toList();
    }

    /** 给定一批路径，返回其中**没有**归属登记的（供测试与巡检使用）。 */
    public static List<String> unclassified(Collection<String> paths) {
        return paths.stream().filter(p -> !BY_PATH.containsKey(p)).toList();
    }
}
