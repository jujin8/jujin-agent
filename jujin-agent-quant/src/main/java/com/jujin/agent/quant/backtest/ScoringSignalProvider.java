package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.factor.StockFactors;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.contract.StrategyDef;
import com.jujin.agent.quant.contract.GateContext;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.backtest.trade.RiskManager;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static java.util.Collections.unmodifiableMap;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.contract.UniverseFilter;
import com.jujin.agent.data.port.MetaRow;
import com.jujin.agent.data.port.KlineReadPort;
import com.jujin.agent.data.port.FactorStorePort;
import com.jujin.agent.data.port.MarketSnapshotPort;
import com.jujin.agent.data.port.FundamentalPort;

/**
 * 评分驱动信号源 — 基于 {@link FactorEngine} 多因子模型生成选股信号。
 *
 * <p>内在组合一个 TradingStrategy 和全量多因子评分能力，
 * 在每个交易日：全量评分 → 策略评估 → 输出操作指令。
 *
 * <p>FillModel（次日开盘成交）由 {@link BacktestEngine} 管理，
 * 与本类无关。
 */
public class ScoringSignalProvider implements SignalProvider {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.quant.backtest");

    /** Factor name → Factor 静态映射，避免 toStockFactors 中重复遍历 Factor.values()。 */
    private static final Map<String, Factor> FACTOR_BY_NAME;
    static {
        var m = new HashMap<String, Factor>();
        for (var f : Factor.values()) m.put(f.name(), f);
        FACTOR_BY_NAME = unmodifiableMap(m);
    }

    private final StrategyPlugin plugin;
    private volatile TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;
    private final SectorHeatService sectorHeatService;
    private final FactorStorePort precomputedStore;
    private final MarketSnapshotPort marketStore;
    private final FactorEngine factorEngine;

    /**
     * 本次回测的**可复现性诊断**：实时补算用过几次、补了哪些日期。
     *
     * <p>为什么必须记下来：补算只改内存、不回写 H2（2026-10-15 的可复现性修复），
     * 代价是"这次回测的因子'一部分来自 H2、一部分来自现算'"这件事只出现在日志里。
     * 日志会滚掉，而**同参数两次跑出不同收益**时，第一个要回答的就是
     * "这两次是不是补算了不同的日期"。所以把它写进结果文件，跟着 runId 一起留档。
     */
    private final java.util.concurrent.atomic.AtomicInteger supplementedStocks =
        new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Set<String> supplementedDates =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile java.util.List<String> supplementedFactors = java.util.List.of();

    /** 评分磁盘缓存格式版本 — 因子集合 + 四策略权重 + 数据语义版本变化时整体失效。
     *  <p>权重必须纳入：调因子权重后若复用旧缓存，分数仍是旧权重算的（结果错误）。
     *  <p>数据语义版本（{@link FactorStorePort#DATA_VERSION}）
     *  必须纳入：数据修复（如量能单元、流动比率单位）不改变因子枚举/权重，但会改变因子值，
     *  旧缓存若不失效会静默复用错误分数。
     *  <p>因子数据依赖指纹（{@link #dataFingerprint()}）必须纳入：板块快照/新闻/资金流缓存
     *  是实时采集的，重算因子表后这些依赖可能已更新（因子值漂移），旧评分缓存必须失效。 */
    /** 完整缓存版本 = 本策略权重哈希 + 数据语义版本 + 因子数据依赖指纹（实例级，首次计算后缓存）。 */
    private volatile String scoreCacheVersion;

    private String scoreCacheVersion() {
        if (scoreCacheVersion == null) {
            scoreCacheVersion = "v3-" + Integer.toHexString(weightsHash())
                + "-d" + FactorStorePort.DATA_VERSION
                + "-f" + dataFingerprint();
        }
        return scoreCacheVersion;
    }

    /**
     * 因子数据依赖指纹 —— 板块签名 + **公开库文件 mtime**（SHA-256 截断，短串避免文件名过长）。
     *
     * <h3>为什么改成看库文件</h3>
     * 旧实现读的是 {@code market/kline/**}、{@code market/kline/adj}、{@code store/fundamentals.mv.db}
     * 的 mtime —— 这些路径在 2026-11-06 五库分家后**已经不存在**（实查 {@code data/market/}
     * 只剩 {@code stocks.jsonl}）。于是指纹恒为常量：K 线/复权/财报怎么变都不会让评分缓存失效。
     *
     * <p>现在直接取五个公开库的 mtime。其中 {@code factor.db} 必须包含：重算因子可以在
     * {@code DATA_VERSION} 不变的情况下改变数值（2026-11-09 财报深度修复就是如此），
     * 不纳入就会静默复用旧评分。
     *
     * <p><b>当前状态</b>：生产入口没有调用 {@link #withAppDir}，磁盘评分缓存实际未启用；
     * 这里修的是"一旦启用就正确"，不改变现存行为。
     */
    private String dataFingerprint() {
        String sector = sectorHeatService == null ? "" : sectorHeatService.sectorSignature();
        return dataFingerprint(com.jujin.agent.data.StoragePaths.data(), sector);
    }

    /** 指纹计算本体（测试可见：dataDir 由调用方给，避免依赖全局 StoragePaths）。 */
    static String dataFingerprint(java.nio.file.Path dataDir, String sectorSignature) {
        var sb = new StringBuilder(sectorSignature == null ? "" : sectorSignature);
        for (var db : DATA_DBS) {
            sb.append('|').append(db).append('=').append(fileMtime(dataDir.resolve(db)));
        }
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            var digest = md.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /** 计入指纹的公开库（顺序固定，保证同数据同指纹）。 */
    private static final java.util.List<String> DATA_DBS = java.util.List.of(
        com.jujin.agent.data.StoragePaths.DB_QUOTE,       // bars + adj_factor + 指数行
        com.jujin.agent.data.StoragePaths.DB_FACTOR,      // 预计算因子/技术指标
        com.jujin.agent.data.StoragePaths.DB_FUNDAMENTAL, // 财报
        com.jujin.agent.data.StoragePaths.DB_EVENT,       // 新闻/公告
        com.jujin.agent.data.StoragePaths.DB_SNAPSHOT);   // 估值/两融/资金流/一致预期/板块

    /** 单文件修改时间（毫秒），不存在返回 0。 */
    private static long fileMtime(java.nio.file.Path file) {
        try { return java.nio.file.Files.getLastModifiedTime(file).toMillis(); }
        catch (Exception e) { return 0; }
    }

    /** 缓存文件是否按策略隔离（value 的行业标准化排序无法从原始分数重建，必须隔离）。 */
    private static final boolean STRATEGY_SCOPED_CACHE = true;

    /**
     * 本策略权重哈希（按策略隔离，不掺入其他策略）——
     * 历史缺陷：全局 4 策略哈希使任一策略权重微调 → 其余策略评分缓存全部失效重算，
     * 而重算依赖的实时数据已漂移（如 K 线尾部更新），混沌放大后动量结果 ±110pp 跳变。
     */
    private int weightsHash() {
        var parts = new java.util.ArrayList<String>();
        plugin.factorWeights().forEach((f, w) -> parts.add(plugin.id() + ":" + f.name() + "=" + w));
        java.util.Collections.sort(parts);
        return java.util.Arrays.hashCode(parts.toArray());
    }

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 会话级风控状态 — 每次回测实例一份，随回测销毁，杜绝跨回测污染。 */
    private final RiskManager riskManager = new RiskManager();

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private volatile LocalDate scoreCacheDate;
    private volatile List<StockScore> scoreCache;

    /** 缓存保留天数，超过该天数的旧版本缓存会被清理。默认 7，由工厂经 @Value 注入（全级联可见）。 */
    private int cacheMaxDays = 7;

    /** 基本面查询缓存（跨刷新复用）：key = code|yyyy-MM（财报发布滞后 90 天，月内不变）。 */
    private final java.util.Map<String, List<String>> fundCache = new ConcurrentHashMap<>();

    /** 应用根目录，非 null 时启用磁盘缓存。 */
    private java.nio.file.Path homeDir;

    /** 市场择时门控（null = 不启用）。见 {@link TimingGate}。 */
    private volatile TimingGate timingGate;

    /** 本次回测的参数覆盖（形态还原门控阈值等）— 逐次回测可传，无需重编译。 */
    private volatile java.util.Map<String, Double> overrides = java.util.Map.of();

    /**
     * 本轮生效的交易参数（持仓数上限、止损、择时门控…）——**策略与组合构建共用同一份**。
     *
     * <p>原来这里有两个来源：策略在构造时把 {@code defaultsFor(id).trade()} 烘进实例，
     * 组合构建每次调用又自己取一遍 defaults —— 于是"回测传了 topN"这种覆盖
     * 即使接进策略，也会在组合层被默认值盖回去。收敛成一个字段才说得清。
     */
    private StrategyParams.TradeParams tradeParams;

    public ScoringSignalProvider(StrategyPlugin plugin, StockInfoIndex stockInfoIndex,
                                  KlineReadPort klineStore,
                                  FundamentalPort finDataStore,
                                  SectorHeatService sectorHeatService,
                                  FactorStorePort precomputedStore,
                                  MarketSnapshotPort marketStore,
                                  FactorEngine factorEngine) {
        this.plugin = plugin;
        this.tradeParams = StrategyParams.defaultsFor(plugin.id()).trade();
        this.strategy = plugin.createStrategy();
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
        this.factorEngine = factorEngine;
    }

    /** 设置缓存保留天数（旧实现读 System.getProperty，env/config.json/CLI 全旁路）。 */
    public ScoringSignalProvider withCacheMaxDays(int days) {
        if (days > 0) this.cacheMaxDays = days;
        return this;
    }


    /** 设置应用根目录，启用磁盘缓存。路径示例: ~/.jujin-agent */
    public ScoringSignalProvider withAppDir(java.nio.file.Path homeDir) {
        this.homeDir = homeDir;
        return this;
    }

    /** 启用市场择时门控（按每日市场择时分过滤新开仓/加仓）。 */
    public ScoringSignalProvider withTimingGate(TimingGate gate) {
        this.timingGate = gate;
        return this;
    }

    /** 设置评分刷新间隔（交易日）。默认 5；由工厂按策略参数注入（动量 10/价值 20/GARP 10）。 */
    public ScoringSignalProvider withScoreRefreshInterval(int interval) {
        if (interval > 0) this.scoreRefreshInterval = interval;
        return this;
    }

    /**
     * 覆盖本轮交易参数（回测按次传 {@code topN} 等）。
     *
     * <p>会**重建策略实例**：策略在构造时就把参数烘进去了（动量策略用
     * {@code holdCount/2} 判断"砍掉一半浮盈仓"），只换组合层那份会造成两层不一致。
     */
    public ScoringSignalProvider withTradeParams(StrategyParams.TradeParams trade) {
        if (trade == null) return this;
        // 工厂每次回测都会调一次；参数与默认值相同就没必要再建一个策略实例
        if (trade.equals(this.tradeParams)) return this;
        // 先构造后发布：两个字段分开赋值，中途被读到就会拿到"新参数 + 旧策略"。
        // （目前唯一调用点在交给引擎线程之前，但没有理由留这个缝。）
        var rebuilt = plugin.createStrategy(trade,
            StrategyParams.defaultsFor(plugin.id()).timing());
        this.strategy = rebuilt;
        this.tradeParams = trade;
        return this;
    }

    /** 本轮生效的交易参数（测试/诊断用）。 */
    public StrategyParams.TradeParams tradeParams() { return tradeParams; }

    /** 设置本次回测的参数覆盖（形态还原门控阈值等）。 */
    public ScoringSignalProvider withOverrides(java.util.Map<String, Double> m) {
        if (m != null && !m.isEmpty()) this.overrides = java.util.Map.copyOf(m);
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        var copy = new ScoringSignalProvider(plugin, stockInfoIndex,
            klineStore, finDataStore, sectorHeatService, precomputedStore, marketStore, factorEngine);
        copy.homeDir = this.homeDir;
        copy.timingGate = this.timingGate;
        copy.scoreRefreshInterval = this.scoreRefreshInterval;  // 历史缺陷：漏拷刷新间隔
        copy.cacheMaxDays = this.cacheMaxDays;
        copy.overrides = this.overrides;
        copy.withTradeParams(this.tradeParams);   // 策略实例不共享：每个日期树各一份参数
        copy.fundCache.putAll(this.fundCache);
        return copy;
    }

    /** 返回关联的策略插件。 */
    public StrategyPlugin plugin() { return plugin; }

    /** 返回关联的策略定义（兼容层，新代码用 {@link #plugin()}）。 */
    public StrategyDef definition() { return strategy.definition(); }

    @Override
    public String strategyId() { return plugin.id(); }

    /**
     * 本次回测的可复现性诊断（写入结果文件，见 {@link BacktestSerializer}）。
     *
     * <p>{@code supplementedStocks > 0} 意味着**这一跑用了现算因子**，与"H2 因子齐全"
     * 的那一跑不是同一份输入 —— 两次结果不同时先看这里，而不是先怀疑引擎。
     */
    public java.util.Map<String, Object> diagnostics() {
        var m = new java.util.LinkedHashMap<String, Object>();
        boolean used = supplementedStocks.get() > 0;
        m.put("realtimeSupplementUsed", used);
        m.put("realtimeSupplementedStocks", supplementedStocks.get());
        m.put("realtimeSupplementedDays", supplementedDates.size());
        m.put("realtimeSupplementedFactors", supplementedFactors);
        return m;
    }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        List<StockScore> ranked = getScores(date);
        // 记住当日分数：引擎要拿它作为决策的"置信度"写进账本（见 SignalProvider#lastScores）
        var scores = new java.util.HashMap<String, Double>(ranked.size() * 2);
        for (var sc : ranked) scores.put(sc.code(), sc.compositeFor(plugin.id()));
        this.lastScores = java.util.Map.copyOf(scores);
        var ctx = new DateContext(date, snapshot, holdings, availableCash, ranked, overrides);
        var intent = strategy.assess(ctx);
        var orders = riskManager.execute(intent, ctx, tradeParams);
        if (timingGate != null) {
            orders = timingGate.filter(orders, snapshot.timingScore());
        }
        return orders;
    }

    private volatile java.util.Map<String, Double> lastScores = java.util.Map.of();

    @Override
    public java.util.Map<String, Double> lastScores() {
        return lastScores;
    }

    /** 获取缓存评分（必要时刷新）。供回测信号提供者使用。 */
    public List<StockScore> getScores(LocalDate date) {
        if (scoreCacheDate == null || tradingDaysBetween(scoreCacheDate, date) >= scoreRefreshInterval) {
            var ranked = loadFromDisk(date);
            if (ranked == null) {
                ranked = computeScoresAsOf(date);
                saveToDisk(date, ranked);
            }
            scoreCacheDate = date;
            scoreCache = ranked;
        }
        return scoreCache;
    }

    private static int tradingDaysBetween(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }

    /** 元信息预筛：market 库 chunk 优先，缺失即无（stock_daily_meta 遗留回退已移除）。 */
    private Map<String, MetaRow> loadMetaForDate(LocalDate asOf) {
        if (marketStore != null) {
            var rows = marketStore.getDailyChunk(asOf).orElse(null);
            if (rows != null) {
                var result = new HashMap<String, MetaRow>(rows.size());
                for (var e : rows.entrySet()) {
                    var r = e.getValue();
                    result.put(e.getKey(),
                        new MetaRow(r.isSt(), r.tradeable(), r.liquid()));
                }
                return result;
            }
        }
        return Map.of();
    }

    // ═══════════════════════════════════════════════════════════════
    // 磁盘缓存
    // ═══════════════════════════════════════════════════════════════

    /** 从磁盘加载指定日期的评分结果。无文件或解析失败返回 null。 */
    private List<StockScore> loadFromDisk(LocalDate date) {
        if (homeDir == null) return null;
        var dir = homeDir.resolve("outputs/batch/cache");
        String prefix = STRATEGY_SCOPED_CACHE
            ? "scores-" + date + "-" + plugin.id() + "-"
            : "scores-" + date + "-";
        // 精确版本匹配（含权重/数据版本/数据指纹）— prefix+最新 mtime 的旧逻辑会让版本失效机制失效
        var file = dir.resolve(prefix + scoreCacheVersion() + ".jsonl");
        if (!java.nio.file.Files.exists(file)) return null;
        try {
            var lines = java.nio.file.Files.readAllLines(file);
            var scores = new java.util.ArrayList<StockScore>(lines.size());
            for (String line : lines) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                    scores.add(parseScoreJson(obj));
                } catch (Exception ignored) {}
            }
            if (!scores.isEmpty()) {
                LOG.info("磁盘缓存命中: {} 只股票 @{}", scores.size(), date);
                return scores;
            }
        } catch (Exception e) {
            LOG.warn("读取磁盘缓存失败 @{}: {}", date, e.getMessage());
        }
        return null;
    }

    /** 将评分结果写入磁盘，并清理旧版本缓存。 */
    private void saveToDisk(LocalDate date, List<StockScore> scores) {
        if (homeDir == null || scores.isEmpty()) return;
        try {
            var dir = homeDir.resolve("outputs/batch/cache");
            java.nio.file.Files.createDirectories(dir);
            var file = dir.resolve((STRATEGY_SCOPED_CACHE
                ? "scores-" + date + "-" + plugin.id() + "-"
                : "scores-" + date + "-")
                + scoreCacheVersion() + ".jsonl");
            var sb = new StringBuilder(scores.size() * 120);
            for (var s : scores)
                sb.append(com.jujin.freeway.commons.json.JsonUtils.stringify(s.toJson())).append('\n');
            java.nio.file.Files.writeString(file, sb.toString(),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            LOG.info("磁盘缓存写入: {} 只股票 @{}", scores.size(), date);
            // 保存成功后清理旧缓存
            cleanStaleCache(dir, date);
        } catch (Exception e) {
            LOG.warn("写入磁盘缓存失败 @{}: {}", date, e.getMessage());
        }
    }

    /**
     * 清理过期和同日期旧版本缓存。
     * <p>策略:
     * <ul>
     *   <li>删除超过 {@link #cacheMaxDays} 天的所有缓存文件</li>
     *   <li>对于当前日期，只保留最新版本的缓存（删除同日期旧版本）</li>
     * </ul>
     */
    private void cleanStaleCache(java.nio.file.Path dir, LocalDate currentDate) {
        try (var stream = java.nio.file.Files.list(dir)) {
            var files = stream
                .filter(p -> p.toString().endsWith(".jsonl"))
                .toList();
            var today = LocalDate.now();
            int deletedCount = 0;
            long freedBytes = 0;

            // 按日期分组，找出每个日期的最新版本文件
            var latestByVersion = new HashMap<String, java.nio.file.Path>();
            var oldFiles = new ArrayList<java.nio.file.Path>();

            for (var file : files) {
                String fileName = file.getFileName().toString();
                // 解析日期: scores-2026-09-06-*.jsonl
                if (!fileName.startsWith("scores-")) continue;
                String dateStr = fileName.substring(7, 17); // 2026-09-06
                LocalDate fileDate;
                try {
                    fileDate = LocalDate.parse(dateStr);
                } catch (Exception e) {
                    continue;
                }

                // 超过保留天数的文件直接删除
                if (fileDate.isBefore(today.minusDays(cacheMaxDays))) {
                    long size = java.nio.file.Files.size(file);
                    java.nio.file.Files.delete(file);
                    deletedCount++;
                    freedBytes += size;
                    continue;
                }

                // 对于当前日期，只保留最新版本
                if (fileDate.equals(currentDate)) {
                    String version = extractVersion(fileName);
                    var existing = latestByVersion.get(version);
                    if (existing == null) {
                        latestByVersion.put(version, file);
                    } else {
                        // 删除旧版本（按文件修改时间比较）
                        if (java.nio.file.Files.getLastModifiedTime(file)
                                .compareTo(java.nio.file.Files.getLastModifiedTime(existing)) > 0) {
                            // current is newer, delete existing
                            long size = java.nio.file.Files.size(existing);
                            java.nio.file.Files.delete(existing);
                            deletedCount++;
                            freedBytes += size;
                            latestByVersion.put(version, file);
                        } else {
                            // existing is newer, delete current
                            long size = java.nio.file.Files.size(file);
                            java.nio.file.Files.delete(file);
                            deletedCount++;
                            freedBytes += size;
                        }
                    }
                }
            }

            if (deletedCount > 0) {
                LOG.info("缓存清理: 删除 {} 个文件, 释放 {} MB", deletedCount, freedBytes / 1048576);
            }
        } catch (Exception e) {
            LOG.debug("缓存清理失败: {}", e.getMessage());
        }
    }

    /** 从文件名提取版本标识（版本串本身含 '-'，必须按前缀剥离，不能 lastIndexOf）。
     * scores-2026-09-06-aigu-v3-1a2b-d6-f0123456.jsonl → v3-1a2b-d6-f0123456 */
    private static final java.util.regex.Pattern SCORE_FILE_PATTERN =
        java.util.regex.Pattern.compile("^scores-\\d{4}-\\d{2}-\\d{2}-(?:[A-Za-z]+-)?(.+)\\.jsonl$");

    private static String extractVersion(String fileName) {
        var m = SCORE_FILE_PATTERN.matcher(fileName);
        return m.matches() ? m.group(1) : "";
    }

    /** 从 JSON 对象反序列化 StockScore，兼容 BatchScoringService 格式。 */
    private static StockScore parseScoreJson(com.jujin.freeway.commons.json.JsonObject obj) {
        var code = nvl(obj.getString("code"), "");
        var name = nvl(obj.getString("name"), "");
        var industry = nvl(obj.getString("industry"), "");
        double ts = ndv(obj.getDouble("techScore"));
        double fs = ndv(obj.getDouble("fundamentalScore"));
        double ss = ndv(obj.getDouble("sentimentScore"));
        double fls = ndv(obj.getDouble("flowScore"));
        double vs = ndv(obj.getDouble("valueScore"));
        double ms = ndv(obj.getDouble("momentumScore"));
        double grs = ndv(obj.getDouble("garpScore"));
        double ags = ndv(obj.getDouble("aiguScore"));
        double vals = ndv(obj.getDouble("valuationScore"));
        double bs = ndv(obj.getDouble("bearStrike"));
        double cs = ndv(obj.getDouble("counterStrike"));
        double cz = ndv(obj.getDouble("consolZone"));
        // roadmapStage=0 是真实信号（出货期，AIGU 路线图卖出门槛 <10），
        // 不能被默认值 10 吞掉——只有字段缺失时才用 10
        Double rs = obj.getDouble("roadmapStage");
        // 形态三件套：旧文件无这三个字段 → 0（无基座，形态门控不通过）
        double ab = ndv(obj.getDouble("aiguBase"));
        double abr = ndv(obj.getDouble("aiguBear"));
        double ast = ndv(obj.getDouble("aiguStrike"));
        double apb = ndv(obj.getDouble("aiguPullback"));
        return new StockScore(code, name, industry, ts, fs, ss, fls, vs, ms, grs, ags, vals,
            rs != null ? rs : 10, bs, cs, cz, ab, abr, ast, apb);
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }

    // ═══════════════════════════════════════════════════════════════
    // 评分（多因子引擎统一入口）
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(LocalDate asOf) {
        var def = plugin;
        var allFactors = loadMergedFactors(asOf);
        if (allFactors.isEmpty()) return List.of();

        var entries = new ArrayList<>(allFactors.entrySet());
        var scored = runParallelScoring(entries, asOf);

        var scoredList = new ArrayList<>(scored);
        plugin.postProcess(scoredList);
        scoredList.sort((a, b) -> {
            int cmp = Double.compare(b.getValue(), a.getValue());
            return cmp != 0 ? cmp : a.getKey().code().compareTo(b.getKey().code());
        });

        if (LOG.isInfoEnabled() && !scoredList.isEmpty()) {
            String top = scoredList.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(), en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, plugin.id(), scoredList.size(), top);
        }
        return scoredList.stream().map(Map.Entry::getKey).toList();
    }

    /** 加载因子数据并合并技术指标。 */
    private Map<String, Map<String, Double>> loadMergedFactors(LocalDate asOf) {
        if (precomputedStore == null) {
            throw new IllegalStateException(
                "FactorStorePort 未配置。\n"
                + "请在启动参数中配置数据库连接，或调用 POST /api/precompute/factor 先预计算");
        }
        var allFactors = precomputedStore.getAllFactorsForDate(asOf);
        var techFactors = precomputedStore.getAllTechForDate(asOf);
        // store 异常路径返回不可变 Map.of()；merge 与 ensureFactorsPresent 都要变异 —— 无条件拷贝成可变 Map
        var merged = new java.util.HashMap<>(allFactors);
        for (var e : techFactors.entrySet()) {
            merged.merge(e.getKey(), e.getValue(), (a, b) -> { a.putAll(b); return a; });
        }
        allFactors = merged;
        if (allFactors.isEmpty()) {
            throw new IllegalStateException(
                "缺少 " + asOf + " 的预计算因子数据。\n"
                + "请先调用 POST /api/precompute/factor（from=" + asOf.minusDays(30) + " --to " + asOf
                + "\n如果 fa 命令不可用，请启动后端后通过 POST /api/precompute/factor 触发预计算。");
        }

        // ── Fallback: H2 缺新因子 → FactorEngine 实时补算 ──
        ensureFactorsPresent(allFactors, asOf);

        return allFactors;
    }

    /** 检测并补全：H2缺失时实时补算。若预计算正在运行则跳过，避免重复。 */
    private void ensureFactorsPresent(Map<String, Map<String, Double>> allFactors, LocalDate asOf) {
        // 预计算在跑 → 不补算，等它跑完H2就全了
        if (FactorPrecomputeService.isRunning()) return;
        // 统计每个因子的缺失率
        int total = allFactors.size();
        var missingCount = new HashMap<Factor, Integer>();
        for (var entry : allFactors.entrySet()) {
            for (Factor f : Factor.values()) {
                if (f.category() == Factor.Category.TECHNICAL) continue;
                if (!entry.getValue().containsKey(f.name())) {
                    missingCount.merge(f, 1, Integer::sum);
                }
            }
        }
        var missing = new ArrayList<Factor>();
        for (var e : missingCount.entrySet()) {
            // 每个日期独立判定，不使用跨日期累积状态（attemptedThisRun/permanentlyMissing）——
            // 累积会让同一回测内先处理的日期有补算值、后处理的没有，结果依赖日期顺序，
            // 破坏可重现性（2026-10-15 修复）。
            // 稀疏源因子（一致预期/两融/估值/打板/实时）直接跳过：数据本身逐日积累，
            // 历史日期缺失是常态，补算既填不上又要把全市场重算一遍（2026-10-16 加）。
            if (e.getKey().sparseSource()) continue;
            if (e.getValue() > total * 0.3) {  // 超过30%股票缺失 → 全局补算
                missing.add(e.getKey());
                LOG.warn("因子 {} 缺失率 {}/{} ({}%)",
                    e.getKey().name(), e.getValue(), total,
                    Math.round(e.getValue() * 100.0 / total));
            }
        }
        if (missing.isEmpty()) return;

        LOG.warn("H2 缺 {} 个因子({}), 实时补算（仅内存，不回写）...", missing.size(),
            missing.stream().map(Factor::name).limit(5).toList());
        int filled = 0;
        var filledPerFactor = new HashMap<Factor, Integer>();
        // 回测补算只用本地缓存，绝不触发网络拉取（FundamentalsRefreshService 等）
        factorEngine.setCacheOnly(true);
        try {
            for (var e : allFactors.entrySet()) {
                try {
                    var id = stockInfoIndex.getIdentity(e.getKey());
                    if (id == null) continue;
                    var sf = factorEngine.compute(id, asOf);
                    for (Factor f : missing) {
                        if (sf.has(f)) {
                            e.getValue().put(f.name(), sf.get(f));
                            filledPerFactor.merge(f, 1, Integer::sum);
                        }
                    }
                    filled++;
                } catch (Exception ignored) {}
            }
        } finally {
            factorEngine.setCacheOnly(false);
        }
        LOG.info("实时补算完成: {} 只（内存态，H2 未改动）", filled);
        if (filled > 0) {
            supplementedStocks.addAndGet(filled);
            supplementedDates.add(asOf.toString());
            supplementedFactors = missing.stream().map(Factor::name).sorted().toList();
        }

        // ── 可重现性约定（2026-10-15 修复）──
        // 旧实现在此把补算结果 upsertFactors 回写 H2，导致：
        //   ① 首跑 = "H2 旧值 + 补算值" 混合态，后续跑 = 回写后的 H2 值，
        //      同参数结果不同（2024 窗口 +16.73%/9笔 → +29.30%/12笔）；
        //   ② attemptedThisRun/permanentlyMissing 跨日期累积，使同一回测内
        //      先处理的日期有补算值、后处理的日期没有，结果依赖日期处理顺序。
        // 现在：只改内存、绝不落库；且每个日期独立判定，无跨日期状态。
        // 需要真正补齐 H2 请显式跑 precompute（POST /api/precompute/factor），
        // 那是唯一允许写 H2 的路径。
        if (filled > 0) {
            LOG.warn("补算了 {} 只股票的 {} 个因子（因子缺失率>30%），本次回测用的是"
                + "实时补算值而非 H2 值。若需与历史回测严格对齐，请先对 {} 附近区间跑"
                + "POST /api/precompute/factor from={} to={}",
                filled, missing.size(), asOf, asOf.minusDays(30), asOf);
        }
    }

    /** 虚拟线程并行评分。预加载元信息 + 预过滤 + 单 executor 全量提交。 */
    private java.util.Queue<Map.Entry<StockScore, Double>> runParallelScoring(
            List<Map.Entry<String, Map<String, Double>>> entries, LocalDate asOf) {
        // 一次性预加载全市场元信息，避免每只股票独立查库/K线文件
        var metaAll = loadMetaForDate(asOf);
        var scored = new ConcurrentLinkedQueue<Map.Entry<StockScore, Double>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var entry : entries) {
                String code = entry.getKey();
                // 预过滤：基于预计算元信息的快速拦截，避免 VT 创建和 fundCache 查询
                var meta = metaAll.get(code);
                if (meta != null) {
                    if (meta.isSt()) continue;
                    if (!meta.tradeable()) continue;
                    if (!meta.liquid()) continue;
                } else {
                    // daily_chunk 缺失该股元信息（退市/停牌股常缺席）→ 用股票名兜底拦截退市/ST
                    var id = stockInfoIndex.getIdentity(code);
                    if (id == null || UniverseFilter.defaultFilter().isStStock(id.name())) continue;
                }
                Map<String, Double> rawFactors = entry.getValue();
                executor.execute(() -> {
                    var result = scoreOneStock(code, rawFactors, asOf, fundCache);
                    if (result != null) scored.add(result);
                });
            }
        }
        return scored;
    }

    /** 对单只股票执行因子→评分，元信息/流动性已在 {@link #runParallelScoring} 预滤。 */
    private AbstractMap.SimpleEntry<StockScore, Double> scoreOneStock(
            String code, Map<String, Double> rawFactors, LocalDate asOf,
            Map<String, List<String>> fundCache) {
        try {
            var identity = stockInfoIndex.getIdentity(code);
            if (identity == null) return null;

            // 一次查询基本面数据（仅需要基本面闸门的策略），供插件 gate 使用
            List<String> fundLines = null;
            if (plugin.needsFundamentals()) {
                String key = code + "|" + asOf.getYear() + "-" + asOf.getMonthValue();
                fundLines = fundCache.computeIfAbsent(key,
                    k -> finDataStore.queryHistory(code, asOf, 90, 8));
            }
            if (!plugin.gate(new GateContext(fundLines))) return null;

            var factors = toStockFactors(rawFactors);
            if (factors.available() < 3) return null;

            double custom = plugin.score(factors);
            var ss = buildScore(factors, identity, plugin);
            return new AbstractMap.SimpleEntry<>(ss, custom);
        } catch (Exception e) {
            LOG.warn("评分异常 {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** 从因子构建 StockScore。仅计算当前策略分，其余填充中性 50。 */
    private static StockScore buildScore(StockFactors factors, StockIdentity identity, StrategyPlugin plugin) {
        double tech = factors.get(Factor.MOMENTUM);
        double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        // 时效性数据源因子已移除（SENTIMENT/FLOW），评分维度中性化
        double sent = 50;
        double flow = 50;
        double mine = plugin.score(factors);
        double vs = 50, ms = 50, gs = 50, as = 50;
        switch (plugin.slot()) {
            case VALUE -> vs = mine;
            case MOMENTUM -> ms = mine;
            case GARP -> gs = mine;
            case AIGU -> as = mine;
        }
        double valScore = cheapness(factors);
        double bearStrike = factors.has(Factor.BEAR_STRIKE) ? factors.get(Factor.BEAR_STRIKE) : 50;
        double counterStrike = factors.has(Factor.COUNTER_STRIKE) ? factors.get(Factor.COUNTER_STRIKE) : 50;
        double consolZone = factors.has(Factor.CONSOL_ZONE) ? factors.get(Factor.CONSOL_ZONE) : 50;
        double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;
        double aiguBase = factors.has(Factor.AIGU_BASE) ? factors.get(Factor.AIGU_BASE) : 0;
        double aiguBear = factors.has(Factor.AIGU_BEAR) ? factors.get(Factor.AIGU_BEAR) : 0;
        double ast = factors.has(Factor.AIGU_STRIKE) ? factors.get(Factor.AIGU_STRIKE) : 0;
        double apb = factors.has(Factor.AIGU_PULLBACK) ? factors.get(Factor.AIGU_PULLBACK) : 0;
        return new StockScore(identity.code(), identity.name(),
            "", tech, fund, sent, flow, vs, ms, gs, as, valScore, roadmap, bearStrike, counterStrike, consolZone,
            aiguBase, aiguBear, ast, apb);
    }

    private static StockFactors toStockFactors(Map<String, Double> raw) {
        var map = new EnumMap<Factor, Double>(Factor.class);
        for (var e : raw.entrySet()) {
            Factor f = FACTOR_BY_NAME.get(e.getKey());
            if (f != null) map.put(f, e.getValue());
        }
        return StockFactors.of(map);
    }

    /** 有效因子均值 — 只计有真实值的因子（与 cheapness 同口径；旧实现把缺失的 50 当真值平均）。 */
    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        int n = 0;
        for (var x : fs) {
            if (f.has(x)) { s += f.get(x); n++; }
        }
        return n == 0 ? 50 : s / n;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }
}
