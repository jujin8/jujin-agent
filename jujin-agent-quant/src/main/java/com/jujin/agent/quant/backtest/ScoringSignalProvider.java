package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.StockScore;
import com.jujin.agent.quant.StockFactors;
import com.jujin.agent.quant.Factor;
import com.jujin.agent.quant.FactorEngine;
import com.jujin.agent.quant.FactorPrecomputeService;
import com.jujin.agent.quant.SectorHeatService;
import com.jujin.agent.quant.StrategyDef;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.TradingStrategy;
import com.jujin.agent.quant.backtest.trade.DateContext;
import com.jujin.agent.quant.backtest.trade.RiskManager;
import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static java.util.Collections.unmodifiableMap;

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

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final PrecomputedFactorStore precomputedStore;
    private final MarketDailyStore marketStore;
    private final FactorEngine factorEngine;

    /** 评分磁盘缓存格式版本 — 因子集合 + 四策略权重 + 数据语义版本变化时整体失效。
     *  <p>权重必须纳入：调因子权重后若复用旧缓存，分数仍是旧权重算的（结果错误）。
     *  <p>数据语义版本（{@link com.jujin.agent.data.db.PrecomputedFactorStore#DATA_VERSION}）
     *  必须纳入：数据修复（如量能单元、流动比率单位）不改变因子枚举/权重，但会改变因子值，
     *  旧缓存若不失效会静默复用错误分数。
     *  <p>因子数据依赖指纹（{@link #dataFingerprint()}）必须纳入：板块快照/新闻/资金流缓存
     *  是实时采集的，重算因子表后这些依赖可能已更新（因子值漂移），旧评分缓存必须失效。 */
    /** 完整缓存版本 = 本策略权重哈希 + 数据语义版本 + 因子数据依赖指纹（实例级，首次计算后缓存）。 */
    private volatile String scoreCacheVersion;

    private String scoreCacheVersion() {
        if (scoreCacheVersion == null) {
            scoreCacheVersion = "v3-" + Integer.toHexString(weightsHash())
                + "-d" + com.jujin.agent.data.db.PrecomputedFactorStore.DATA_VERSION
                + "-f" + dataFingerprint();
        }
        return scoreCacheVersion;
    }

    /**
     * 因子数据依赖指纹 — 板块快照签名 + 新闻/资金流缓存最新写入时点，SHA-256 截断。
     * 因子表重算依赖这些实时数据；重算后指纹变化 → 评分缓存自动失效。
     * 哈希为短字符串，避免超长缓存文件名（"File name too long"）。
     */
    private String dataFingerprint() {
        var sb = new StringBuilder();
        sb.append(sectorHeatService.sectorSignature());
        if (appDir != null) {
            sb.append("|news=").append(maxMtime(appDir.resolve(
                com.jujin.agent.data.StoragePaths.MARKET_NEWS)));
            sb.append("|flow=").append(maxMtime(appDir.resolve(
                com.jujin.agent.data.StoragePaths.MARKET_FUNDFLOW)));
            // K 线尾部更新必须入指纹: 服务重启的 watchlist 陈旧采集更新大盘股 K 线,
            // 因子窗口(120日)受尾部影响 → 评分微变 → 动量混沌放大 ±110pp(2026-08 实测)。
            sb.append("|kline=").append(maxMtime(appDir.resolve(
                com.jujin.agent.data.StoragePaths.MARKET_KLINE).resolve("CN")));
            // 指数 K 线(REL_MOMENTUM 市场项)与财务库也必须入指纹:
            // 回填补指数/财报后旧缓存若继续命中 → 评分用的是"数据不足时代"的值
            // (000905 仅 400 根时 marketTerm=0、财报缺失时 EPS_GROWTH 中性) —
            // 2026-08 实测 +70.9%(回填前缓存) vs -19.3%(回填后重算) 即此缺陷。
            sb.append("|klineIdx=").append(maxMtime(appDir.resolve(
                com.jujin.agent.data.StoragePaths.MARKET_KLINE).resolve("CN/index")));
            sb.append("|fin=").append(fileMtime(appDir.resolve("store/fundamentals.mv.db")));
        }
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            var digest = md.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /** 目录内文件最大修改时间（毫秒），无文件返回 0。 */
    private static long maxMtime(java.nio.file.Path dir) {
        try (var stream = java.nio.file.Files.list(dir)) {
            return stream.mapToLong(p -> {
                try { return p.toFile().lastModified(); } catch (Exception e) { return 0; }
            }).max().orElse(0);
        } catch (Exception e) {
            return 0;
        }
    }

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
        var def = strategy.definition();
        var parts = new java.util.ArrayList<String>();
        def.factorWeights().forEach((f, w) -> parts.add(def.id() + ":" + f.name() + "=" + w));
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

    /** 基本面查询缓存（跨刷新复用）：key = code|yyyy-MM（财报发布滞后 90 天，月内不变）。 */
    private final java.util.Map<String, List<String>> fundCache = new ConcurrentHashMap<>();

    /** 已确认永久缺失的因子（实时补算后仍 0 命中 → 本回测内不再重试）。 */
    private final java.util.Set<Factor> permanentlyMissing = ConcurrentHashMap.newKeySet();

    /** 本回测内已尝试过实时补算的因子（无论是否成功，每因子最多补算一次）。 */
    private final java.util.Set<Factor> attemptedThisRun = ConcurrentHashMap.newKeySet();

    /** 应用根目录，非 null 时启用磁盘缓存。 */
    private java.nio.file.Path appDir;

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  KlineStore klineStore,
                                  FinDataStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  PrecomputedFactorStore precomputedStore,
                                  MarketDailyStore marketStore,
                                  FactorEngine factorEngine) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
        this.factorEngine = factorEngine;
    }


    /** 设置应用根目录，启用磁盘缓存。路径示例: ~/.jujin-agent */
    public ScoringSignalProvider withAppDir(java.nio.file.Path appDir) {
        this.appDir = appDir;
        return this;
    }

    /** 设置评分刷新间隔（交易日）。默认 5；由工厂按策略参数注入（动量 10/价值 20/GARP 10）。 */
    public ScoringSignalProvider withScoreRefreshInterval(int interval) {
        if (interval > 0) this.scoreRefreshInterval = interval;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        var copy = new ScoringSignalProvider(strategy, stockInfoIndex,
            klineStore, finDataStore, sectorHeatService, precomputedStore, marketStore, factorEngine);
        copy.appDir = this.appDir;
        copy.scoreRefreshInterval = this.scoreRefreshInterval;  // 历史缺陷：漏拷刷新间隔
        copy.fundCache.putAll(this.fundCache);
        copy.permanentlyMissing.addAll(this.permanentlyMissing);
        copy.attemptedThisRun.addAll(this.attemptedThisRun);
        return copy;
    }

    /** 返回关联的策略定义。 */
    public StrategyDef definition() { return strategy.definition(); }

    @Override
    public String strategyId() { return strategy.definition().id(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        List<StockScore> ranked = getScores(date);
        var ctx = new DateContext(date, snapshot, holdings, availableCash, ranked);
        var intent = strategy.assess(ctx);
        return riskManager.execute(intent, ctx,
            StrategyParams.defaultsFor(strategy.definition().id()).trade());
    }

    /** 获取缓存评分（必要时刷新）。供 MultiStrategySignalProvider 使用。 */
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

    /** 元信息预筛：market 库 chunk 优先，迁移前历史回退预计算库。 */
    private Map<String, PrecomputedFactorStore.MetaRow> loadMetaForDate(LocalDate asOf) {
        if (marketStore != null) {
            var rows = marketStore.getDailyChunk(asOf).orElse(null);
            if (rows != null) {
                var result = new HashMap<String, PrecomputedFactorStore.MetaRow>(rows.size());
                for (var e : rows.entrySet()) {
                    var r = e.getValue();
                    result.put(e.getKey(),
                        new PrecomputedFactorStore.MetaRow(r.isSt(), r.tradeable(), r.liquid()));
                }
                return result;
            }
        }
        return precomputedStore != null
            ? precomputedStore.getAllMetaForDate(asOf)
            : Map.of();
    }

    // ═══════════════════════════════════════════════════════════════
    // 磁盘缓存
    // ═══════════════════════════════════════════════════════════════

    /** 从磁盘加载指定日期的评分结果。无文件或解析失败返回 null。 */
    private List<StockScore> loadFromDisk(LocalDate date) {
        if (appDir == null) return null;
        var dir = appDir.resolve("outputs/batch");
        String prefix = STRATEGY_SCOPED_CACHE
            ? "scores-" + date + "-" + strategy.definition().id() + "-"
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

    /** 将评分结果写入磁盘。 */
    private void saveToDisk(LocalDate date, List<StockScore> scores) {
        if (appDir == null || scores.isEmpty()) return;
        try {
            var dir = appDir.resolve("outputs/batch");
            java.nio.file.Files.createDirectories(dir);
            var file = dir.resolve((STRATEGY_SCOPED_CACHE
                ? "scores-" + date + "-" + strategy.definition().id() + "-"
                : "scores-" + date + "-")
                + scoreCacheVersion() + ".jsonl");
            var sb = new StringBuilder(scores.size() * 120);
            for (var s : scores)
                sb.append(com.jujin.freeway.commons.json.JsonUtils.stringify(s.toJson())).append('\n');
            java.nio.file.Files.writeString(file, sb.toString(),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            LOG.info("磁盘缓存写入: {} 只股票 @{}", scores.size(), date);
        } catch (Exception e) {
            LOG.warn("写入磁盘缓存失败 @{}: {}", date, e.getMessage());
        }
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
        return new StockScore(code, name, industry, ts, fs, ss, fls, vs, ms, grs, ags, vals,
            rs != null ? rs : 10, bs, cs, cz);
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }

    // ═══════════════════════════════════════════════════════════════
    // 评分（多因子引擎统一入口）
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(LocalDate asOf) {
        var def = strategy.definition();
        var allFactors = loadMergedFactors(asOf);
        if (allFactors.isEmpty()) return List.of();

        var entries = new ArrayList<>(allFactors.entrySet());
        var scored = runParallelScoring(entries, def, asOf);

        var scoredList = new ArrayList<>(scored);
        if (def == StrategyDef.VALUE) applyIndustryNormalization(scoredList);
        scoredList.sort((a, b) -> {
            int cmp = Double.compare(b.getValue(), a.getValue());
            return cmp != 0 ? cmp : a.getKey().code().compareTo(b.getKey().code());
        });

        if (LOG.isInfoEnabled() && !scoredList.isEmpty()) {
            String top = scoredList.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(), en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, def.id(), scoredList.size(), top);
        }
        return scoredList.stream().map(Map.Entry::getKey).toList();
    }

    /** 加载因子数据并合并技术指标。 */
    private Map<String, Map<String, Double>> loadMergedFactors(LocalDate asOf) {
        if (precomputedStore == null) {
            throw new IllegalStateException(
                "PrecomputedFactorStore 未配置。\n"
                + "请在启动参数中配置数据库连接，或运行: fa precompute --from YYYY-MM-DD --to YYYY-MM-DD");
        }
        var allFactors = precomputedStore.getAllFactorsForDate(asOf);
        var techFactors = precomputedStore.getAllTechForDate(asOf);
        for (var e : techFactors.entrySet()) {
            allFactors.merge(e.getKey(), e.getValue(), (a, b) -> { a.putAll(b); return a; });
        }
        if (allFactors.isEmpty()) {
            throw new IllegalStateException(
                "缺少 " + asOf + " 的预计算因子数据。\n"
                + "请先运行: fa precompute --from " + asOf.minusDays(30) + " --to " + asOf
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
            if (!permanentlyMissing.contains(e.getKey())
                && !attemptedThisRun.contains(e.getKey())
                && e.getValue() > total * 0.3) {  // 超过30%股票缺失 → 全局补算
                missing.add(e.getKey());
                LOG.warn("因子 {} 缺失率 {}/{} ({:.0f}%)",
                    e.getKey().name(), e.getValue(), total, e.getValue() * 100.0 / total);
            }
        }
        if (missing.isEmpty()) return;

        LOG.warn("H2 缺 {} 个因子({}), 实时补算...", missing.size(),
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
        LOG.info("实时补算完成: {} 只", filled);
        // 每因子本回测只补算一次：完全补不上 → 永久缺失记忆（FLOW/打板等无源因子）；
        // 部分补得上也先跳过后续刷新（预计算补齐数据后，下次回测会重新尝试）
        for (Factor f : missing) {
            attemptedThisRun.add(f);
            if (filledPerFactor.getOrDefault(f, 0) == 0) {
                permanentlyMissing.add(f);
                LOG.info("因子 {} 已标记永久缺失，后续刷新跳过", f.name());
            }
        }

        // 回写 H2: 加速后续回测
        if (filled > 0 && precomputedStore != null) {
            int written = 0;
            for (var e : allFactors.entrySet()) {
                try {
                    precomputedStore.upsertFactors(e.getKey(), asOf, e.getValue(),
                        e.getValue().size());
                    written++;
                } catch (Exception ignored) {}
            }
            LOG.info("实时补算已回写 H2: {} 只", written);
        }
    }

    /** 虚拟线程并行评分。预加载元信息 + 预过滤 + 单 executor 全量提交。 */
    private java.util.Queue<Map.Entry<StockScore, Double>> runParallelScoring(
            List<Map.Entry<String, Map<String, Double>>> entries, StrategyDef def, LocalDate asOf) {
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
                }
                Map<String, Double> rawFactors = entry.getValue();
                executor.execute(() -> {
                    var result = scoreOneStock(code, rawFactors, def, asOf, fundCache);
                    if (result != null) scored.add(result);
                });
            }
        }
        return scored;
    }

    /** 对单只股票执行因子→评分，元信息/流动性已在 {@link #runParallelScoring} 预滤。 */
    private AbstractMap.SimpleEntry<StockScore, Double> scoreOneStock(
            String code, Map<String, Double> rawFactors, StrategyDef def, LocalDate asOf,
            Map<String, List<String>> fundCache) {
        try {
            var identity = stockInfoIndex.getIdentity(code);
            if (identity == null) return null;

            // 一次查询基本面数据，三个闸门复用
            List<String> fundLines = null;
            if (def == StrategyDef.VALUE || def == StrategyDef.MOMENTUM) {
                String key = code + "|" + asOf.getYear() + "-" + asOf.getMonthValue();
                fundLines = fundCache.computeIfAbsent(key,
                    k -> finDataStore.queryHistory(code, asOf, 90, 8));
            }
            if (def == StrategyDef.VALUE) {
                if (!qualityGateOk(fundLines)) return null;
                if (!scaleGateOk(fundLines)) return null;
            }
            if (def == StrategyDef.MOMENTUM && !momentumGateOk(fundLines)) return null;

            var factors = toStockFactors(rawFactors);
            if (factors.available() < 3) return null;

            double custom = def.score(factors);
            var ss = buildScore(factors, identity, def);
            return new AbstractMap.SimpleEntry<>(ss, custom);
        } catch (Exception e) {
            LOG.warn("评分异常 {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** 从因子构建 StockScore。仅计算当前策略分，其余填充中性 50。 */
    private static StockScore buildScore(StockFactors factors, StockIdentity identity, StrategyDef def) {
        double tech = factors.get(Factor.MOMENTUM);
        double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        // 时效性数据源因子已移除（SENTIMENT/FLOW），评分维度中性化
        double sent = 50;
        double flow = 50;
        double vs = (def == StrategyDef.VALUE) ? StrategyDef.VALUE.score(factors) : 50;
        double ms = (def == StrategyDef.MOMENTUM) ? StrategyDef.MOMENTUM.score(factors) : 50;
        double gs = (def == StrategyDef.GARP) ? StrategyDef.GARP.score(factors) : 50;
        double as = (def == StrategyDef.AIGU) ? StrategyDef.AIGU.score(factors) : 50;
        double valScore = cheapness(factors);
        double bearStrike = factors.has(Factor.BEAR_STRIKE) ? factors.get(Factor.BEAR_STRIKE) : 50;
        double counterStrike = factors.has(Factor.COUNTER_STRIKE) ? factors.get(Factor.COUNTER_STRIKE) : 50;
        double consolZone = factors.has(Factor.CONSOL_ZONE) ? factors.get(Factor.CONSOL_ZONE) : 50;
        double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;
        return new StockScore(identity.code(), identity.name(),
            "", tech, fund, sent, flow, vs, ms, gs, as, valScore, roadmap, bearStrike, counterStrike, consolZone);
    }

    private static StockFactors toStockFactors(Map<String, Double> raw) {
        var map = new EnumMap<Factor, Double>(Factor.class);
        for (var e : raw.entrySet()) {
            Factor f = FACTOR_BY_NAME.get(e.getKey());
            if (f != null) map.put(f, e.getValue());
        }
        return StockFactors.of(map);
    }

    /**
     * 基本面质量闸门 — 六维交叉验证, 三层拦截:
     *   1. ROE 为负 / 连续负 → 不赚钱, 排除
     *   2. 利润崩塌 (YoY -30%×2) → 在变烂, 排除
     *   3. 现金质量 < 0.3 → 利润无现金支撑, 排除
     *   4. 杠杆 > 10 倍 → 高杠杆赌博, 排除
     * @param fundLines 预查询的财务数据行（JSONL 格式），null 或空时放行
     */
    private boolean qualityGateOk(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 2) return true;
        try {
            var quarters = parseQuarterlyData(fundLines);
            if (quarters.size() < 2) return true;
            var latest = quarters.get(quarters.size() - 1);
            return checkRoeLayer(quarters, latest)
                && checkProfitDecline(quarters)
                && checkCashQuality(latest)
                && checkLeverage(latest);
        } catch (Exception e) {
            LOG.warn("基本面质量闸门异常: {}", e.getMessage());
            return true;
        }
    }

    /** 单季度财务快照 — 质量闸门使用。 */
    private record Q(LocalDate d, double profit, double roe,
                     double opcf, double eps, double ta, double te) {}

    /** 从财务数据行解析季度记录。 */
    private static List<Q> parseQuarterlyData(List<String> lines) {
        var quarters = new ArrayList<Q>();
        for (String line : lines) {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
            String ds = o.getString("reportDate");
            if (ds == null) continue;
            quarters.add(new Q(
                LocalDate.parse(ds.substring(0, 10)),
                dbl(o, "netProfit"), dbl(o, "roe"),
                dbl(o, "opCashFlowPerShare"), dbl(o, "eps"),
                dbl(o, "totalAssets"), dbl(o, "totalEquity")
            ));
        }
        quarters.sort((a, b) -> a.d.compareTo(b.d));
        return quarters;
    }

    /** ROE 检查：最近一期为正，且连续负不超过 1 期。 */
    private static boolean checkRoeLayer(List<Q> quarters, Q latest) {
        if (latest.roe <= 0) return false;
        int negStreak = 0;
        for (int i = quarters.size() - 1; i >= 0; i--) {
            if (quarters.get(i).roe <= 0) negStreak++; else break;
        }
        return negStreak < 2;
    }

    /** 净利润 YoY 检查：同比跌幅 >30% 的次数少于 2 次。 */
    private static boolean checkProfitDecline(List<Q> quarters) {
        int bigDeclines = 0;
        for (int i = quarters.size() - 1; i >= 0; i--) {
            var cur = quarters.get(i);
            int mmdd = cur.d.getMonthValue() * 100 + cur.d.getDayOfMonth();
            for (int j = i - 1; j >= 0; j--) {
                var prev = quarters.get(j);
                if (prev.d.getMonthValue() * 100 + prev.d.getDayOfMonth() == mmdd && prev.profit > 0) {
                    if ((cur.profit - prev.profit) / prev.profit < -0.30) bigDeclines++;
                    break;
                }
            }
        }
        return bigDeclines < 2;
    }

    /** 现金质量检查：经营现金流 / EPS ≥ 0.3。opcf=0 视为缺数据跳过。 */
    private static boolean checkCashQuality(Q latest) {
        if (latest.eps > 0 && latest.opcf != 0) {
            if (latest.opcf / latest.eps < 0.3) return false;
        }
        return true;
    }

    /** 杠杆检查：总资产 / 净资产 ≤ 10 倍。 */
    private static boolean checkLeverage(Q latest) {
        if (latest.ta > 0 && latest.te > 0) {
            if (latest.ta / latest.te > 10) return false;
        }
        return true;
    }

    /**
     * 动量策略轻量质量闸门 — 排除亏损股和高杠杆垃圾股，
     * 但不做深度基本面审查(保持趋势跟随的敏捷性)。
     * @param fundLines 预查询的财务数据行（JSONL 格式），null 或空时放行
     */
    private boolean momentumGateOk(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 1) return true; // 无数据不拦截
        try {
            for (String line : fundLines.subList(0, Math.min(2, fundLines.size()))) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                if (o == null) continue;
                Double roe = dbl(o, "roe");
                Double debt = dbl(o, "debtRatio");
                // ROE < -30% → 巨亏股,排除（E2: -10→-30 放宽 — v6真实披露日下
                // 更即时的ROE把更多股票排除, 候选池收缩导致选股重构, 放宽回归价格主导）
                if (roe != null && roe < -30) return false;
                // 负债率 > 90% → 极高杠杆,排除（E2: 80→90 放宽）
                if (debt != null && debt > 90) return false;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 价值策略规模闸门 — 需连续两年营收>50亿,防止一次性暴利小微盘混入。
     * 无数据时不拦截(回退到因子层面由SCALE权重判断)。
     * @param fundLines 预查询的财务数据行（JSONL 格式），null 或空时放行
     */
    private boolean scaleGateOk(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 2) return true;
        try {
            // 找最近两份年报的营收
            var annualRevs = new ArrayList<Double>();
            for (String line : fundLines) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                if (!ds.substring(5, 10).equals("12-31")) continue;
                Double rev = dbl(o, "revenue");
                if (rev != null && rev > 0) annualRevs.add(rev);
            }
            // 百亿营收是价值底仓底线
            if (annualRevs.isEmpty()) return true;
            // 仅1份年报时门槛提到200亿(防一次性暴利小微盘)
            if (annualRevs.size() == 1) return annualRevs.get(0) >= 20_000_000_000.0;
            // 多份年报:全部必须>100亿
            for (double rev : annualRevs) {
                if (rev < 10_000_000_000.0) return false;
            }
            return true;
        } catch (Exception e) { return true; }
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    /** 价值型: 行业内PE/PB标准化 — 银行5x和芯片50x不可直接比较。 */
    private void applyIndustryNormalization(ArrayList<Map.Entry<StockScore, Double>> scored) {
        // 按概念标签分组, 计算每组中位数
        // 先一次性获取所有股票的标签，避免重复调用 getConceptTags
        var codeTags = new HashMap<String, List<String>>(scored.size());
        Map<String, List<Double>> tagScores = new HashMap<>();
        for (var e : scored) {
            var code = e.getKey().code();
            var tags = codeTags.get(code);
            if (tags == null) {
                tags = sectorHeatService.getConceptTags(code);
                if (tags.isEmpty()) continue;
                codeTags.put(code, tags);
            }
            String primary = tags.get(0); // 第一个概念标签作为主行业
            tagScores.computeIfAbsent(primary, k -> new ArrayList<>()).add(e.getValue());
        }
        // 组内标准化: 偏离中位数超过15%的部分打折
        for (var e : scored) {
            var code = e.getKey().code();
            var tags = codeTags.get(code);
            if (tags == null || tags.isEmpty()) continue;
            var values = tagScores.get(tags.get(0));
            if (values == null || values.size() < 5) continue;
            values.sort(Double::compareTo);
            double median = values.get(values.size() / 2);
            if (median <= 0) continue;
            double deviation = (e.getValue() - median) / median;
            if (deviation > 0.15) {
                // 偏离行业中位数15%以上的高估值 → 打折
                e.setValue(e.getValue() * (1 - (deviation - 0.15) * 0.5));
            }
        }
    }

    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }
}
