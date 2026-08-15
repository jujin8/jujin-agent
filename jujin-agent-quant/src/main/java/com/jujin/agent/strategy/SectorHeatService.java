package com.jujin.agent.strategy;

import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.StockInfoEnricher;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 板块热度服务 — 从 sector JSONL 快照中读取各板块涨跌幅，
 * 匹配股票的概念标签，提供板块热度打分。
 *
 * <p>用于动量评分中给个股叠加板块热度加权：
 * {@code momentum_adj = momentum_raw * (1 + sectorHeat * 0.3)}
 */
public final class SectorHeatService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorHeatService.class);

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final Path marketDir;
    private final Path infoFile;

    /** 板块热度缓存：板块名 → SectorEntry。TTL 由调用方控制。 */
    private volatile Map<String, SectorEntry> heatCache;
    private volatile LocalDate heatDate;
    private volatile String heatCacheSignature;
    private volatile boolean frozen;

    /** 概念标签缓存: code → List<tag>。懒加载，首次访问时全量读入内存。 */
    private final ConcurrentHashMap<String, List<String>> conceptTagsCache = new ConcurrentHashMap<>();

    /** 板块热度因子缓存: code → 匹配结果。绑定 heatDate，板块快照更新时整体失效。 */
    private final ConcurrentHashMap<String, Double> heatFactorCache = new ConcurrentHashMap<>();
    private volatile LocalDate heatFactorCacheDate;

    // ── asOf 历史快照（回测/预计算前视防护） ──────────────────────
    /** 文件内容懒加载缓存（历史快照按行定位用）。 */
    private final ConcurrentHashMap<String, List<String>> fileLinesCache = new ConcurrentHashMap<>();
    /** 文件 → 每行日期索引。 */
    private final ConcurrentHashMap<String, LocalDate[]> fileDatesCache = new ConcurrentHashMap<>();
    /** asOf → 合并后的历史板块热度（有界窗口，预计算按日顺序访问）。 */
    private final ConcurrentHashMap<LocalDate, Map<String, SectorEntry>> heatAsOfCache = new ConcurrentHashMap<>();
    /** asOf|code → 匹配结果（有界，随 heatAsOfCache 窗口清理）。 */
    private final ConcurrentHashMap<String, Double> heatFactorCacheAsOf = new ConcurrentHashMap<>();
    private static final int ASOF_WINDOW_DAYS = 40;

    @Inject
    public SectorHeatService(@Inject("appDir") Path baseDir,
                              StockInfoIndex stockInfoIndex,
                              StockInfoEnricher stockInfoEnricher) {
        this.marketDir = baseDir.resolve(StoragePaths.MARKET_SECTORS);
        this.infoFile = baseDir.resolve(StoragePaths.MARKET_STOCK_INFO);
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 获取某只股票的板块热度因子 [0.0~1.0]。
     * 返回值可直接作为乘数叠加到动量评分上。
     *
     * @param code 股票代码
     * @return 板块热度系数 0.0~1.0（0 = 无数据/无板块，1 = 最热板块）
     */
    public double getStockSectorHeat(String code) {
        var heat = getLatestHeat();
        if (heat.isEmpty()) return 0;
        LocalDate hd = heatDate;
        if (hd == null) return 0;

        // 版本化缓存：同一板块快照内每股票只匹配一次（预计算 5534×N 天重复调用时收益显著）
        if (!hd.equals(heatFactorCacheDate)) {
            synchronized (this) {
                if (!hd.equals(heatFactorCacheDate)) {
                    heatFactorCache.clear();
                    heatFactorCacheDate = hd;
                }
            }
        }
        Double cached = heatFactorCache.get(code);
        if (cached != null) return cached;

        double v = matchBest(code, heat);
        heatFactorCache.put(code, v);
        return v;
    }

    /**
     * 获取某只股票在指定日期的板块热度因子 [0.0~1.0] — 历史快照，asOf 前视防护。
     *
     * <p>从各板块 JSONL 中取 date ≤ asOf 的最后一条快照（文件按交易日追加）。
     * 无历史快照时回退最新快照（与 {@link #getStockSectorHeat(String)} 一致）。
     *
     * <p>修复：此前 SECTOR_HEAT/MOMENTUM_LEADERSHIP 恒用"最新"快照计算历史日期因子
     * —— 未来数据进入历史因子，且"预计算当天"不同则同日期因子值不同（破坏复现性）。
     */
    public double getStockSectorHeat(String code, LocalDate asOf) {
        if (asOf == null) return getStockSectorHeat(code);
        Map<String, SectorEntry> heat = heatAsOfCache.computeIfAbsent(asOf, this::loadHeatAsOf);
        if (heat.isEmpty()) return getStockSectorHeat(code);  // 无历史快照 → 回退最新
        String key = asOf + "|" + code;
        Double cached = heatFactorCacheAsOf.get(key);
        if (cached != null) return cached;
        double v = matchBest(code, heat);
        heatFactorCacheAsOf.put(key, v);
        pruneAsOfCaches(asOf);
        return v;
    }

    /** 有界窗口清理：只保留最近窗口的 asOf 快照与因子（预计算按日顺序访问）。 */
    private void pruneAsOfCaches(LocalDate asOf) {
        if (heatAsOfCache.size() <= 32) return;
        LocalDate cutoff = asOf.minusDays(ASOF_WINDOW_DAYS);
        heatAsOfCache.keySet().removeIf(d -> d.isBefore(cutoff));
        // 因子键格式 "asOf|code" — 清掉所有 asOf 早于 cutoff 的条目（修复：旧实现
        // 只匹配 cutoff 当天前缀，更早日期因子无限累积）
        heatFactorCacheAsOf.keySet().removeIf(k -> {
            int sep = k.indexOf('|');
            if (sep < 0) return false;
            try {
                return LocalDate.parse(k.substring(0, sep)).isBefore(cutoff);
            } catch (Exception e) {
                return false;
            }
        });
    }

    /** 单股匹配：概念标签 → 板块名，取最优板块涨跌幅。 */
    private double matchBest(String code, Map<String, SectorEntry> heat) {
        var tags = loadConceptTags(code);
        double bestChange = 0;
        if (tags != null && !tags.isEmpty()) {
            for (String tag : tags) {
                var entry = findMatchingSector(heat, tag);
                if (entry != null && entry.changePct > bestChange) {
                    bestChange = entry.changePct;
                }
            }
        }
        return bestChange;
    }

    /** 获取指定日期的板块热力全景（asOf 历史快照；asOf=null 时取最新）。 */
    public Map<String, Object> getHeatMapAsOf(LocalDate asOf) {
        var heat = asOf == null ? getLatestHeat() : heatAsOfCache.computeIfAbsent(asOf, this::loadHeatAsOf);
        String dateStr = asOf != null ? asOf.toString()
            : (heatDate != null ? heatDate.toString() : "");
        return buildHeatMap(heat, dateStr);
    }

    /** 获取当前板块热力全景（用于外部查询和展示）。 */
    public Map<String, Object> getHeatMap() {
        return buildHeatMap(getLatestHeat(), heatDate != null ? heatDate.toString() : "");
    }

    /** 板块热度全景序列化（最新/历史快照共用）。 */
    private static Map<String, Object> buildHeatMap(Map<String, SectorEntry> heat, String dateStr) {
        var result = new LinkedHashMap<String, Object>();
        result.put("date", dateStr);
        List<Map<String, Object>> list = new ArrayList<>();
        for (var e : heat.entrySet()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("name", e.getKey());
            m.put("changePct", e.getValue().changePct);
            m.put("rankPercentile", e.getValue().rankPercentile);
            m.put("leader", e.getValue().leader);
            list.add(m);
        }
        list.sort((a, b) -> Double.compare(
            (Double) b.get("changePct"), (Double) a.get("changePct")));
        result.put("sectors", list);
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private Map<String, SectorEntry> getLatestHeat() {
        // 冻结模式（预计算期间）：锁定当前已加载快照，文件更新不触发重载 —
        // 保证一次预计算内 SECTOR_HEAT 因子严格确定（回测可复现）
        if (frozen) {
            if (heatCache == null) loadHeat();
            return heatCache != null ? heatCache : Map.of();
        }
        if (heatCache != null
            && heatCacheSignature != null
            && heatCacheSignature.equals(currentSectorSignature())) {
            return heatCache;
        }
        return loadHeat();
    }

    /**
     * 冻结板块快照 — 锁定当前已加载数据（首次访问时加载一次），
     * 期间 SectorCollector 更新文件不影响因子计算。预计算结束时调用 {@link #unfreeze()}。
     */
    public void freeze() {
        synchronized (this) {
            frozen = true;
            if (heatCache == null) loadHeat();
        }
        LOG.info("SectorHeatService frozen ({} sectors @{})",
            heatCache != null ? heatCache.size() : 0, heatDate);
    }

    /** 解除冻结 — 恢复签名驱动的自动刷新。 */
    public void unfreeze() {
        synchronized (this) {
            frozen = false;
        }
        LOG.info("SectorHeatService unfrozen");
    }

    private Map<String, SectorEntry> loadHeat() {
        if (heatCache != null
            && heatCacheSignature != null
            && heatCacheSignature.equals(currentSectorSignature())) {
            return heatCache;
        }
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;

        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) {
            LOG.warn("Sector dir not found: {}", marketDir);
            return best;
        }

        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null || files.length == 0) {
            LOG.warn("No sector files found in {}", marketDir);
            return best;
        }
        LOG.debug("Loading sector heat from {} files", files.length);

        for (var f : files) {
            try {
                var lines = Files.readAllLines(f.toPath());
                LOG.debug("  file {}: {} lines", f.getName(), lines.size());
                if (lines.isEmpty()) continue;
                var last = lines.get(lines.size() - 1).strip();
                if (last.isBlank()) continue;

                var obj = JsonUtils.parseObject(last);
                var dateStr = obj.getString("date");
                if (dateStr == null) continue;
                var date = LocalDate.parse(dateStr);

                var snapshot = obj.getArray("snapshot");
                LOG.debug("  snapshot entries: {}", snapshot != null ? snapshot.size() : "null");
                if (snapshot == null || snapshot.isEmpty()) continue;

                var parsed = parseSnapshot(snapshot);
                LOG.debug("  {} sectors from {} (date={})", parsed.size(), f.getName(), date);
                // 选日期最新且条目最多的
                if (bestDate == null || date.isAfter(bestDate) || (date.equals(bestDate) && parsed.size() > best.size())) {
                    best = parsed;
                    bestDate = date;
                }
            } catch (Exception e) {
                LOG.warn("Failed to load sector file {}: {}", f.getName(), e.getMessage());
            }
        }

        if (!best.isEmpty()) {
            synchronized (this) {
                if (bestDate != null && (heatDate == null || !heatDate.isAfter(bestDate))) {
                    heatCache = best;
                    heatDate = bestDate;
                    heatCacheSignature = currentSectorSignature();
                }
            }
            LOG.debug("Sector heat loaded: {} sectors from {}", best.size(), bestDate);
        } else {
            LOG.warn("Sector heat NOT loaded - no data found");
        }
        return heatCache != null ? heatCache : Map.of();
    }

    /** 板块目录文件签名 — 仅 stat，不读内容；文件增删/变化时返回不同值。 */
    /** 板块快照数据签名（文件名:大小:mtime 拼接）— 供外部作因子数据依赖指纹。 */
    public String sectorSignature() {
        return currentSectorSignature();
    }

    /**
     * 加载 date ≤ asOf 的板块热度快照（历史前视防护）。
     * 每个文件取"最后一条 date ≤ asOf"的行解析，多文件按最新日期合并。
     * 文件内容与行日期索引懒加载缓存；结果按 asOf 缓存（有界）。
     */
    private Map<String, SectorEntry> loadHeatAsOf(LocalDate asOf) {
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;

        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) return best;
        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null || files.length == 0) return best;

        for (var f : files) {
            try {
                LocalDate[] dates = fileDatesCache.computeIfAbsent(f.getName(), this::indexFileDates);
                if (dates == null) continue;
                int idx = lastDateAtOrBefore(dates, asOf);
                if (idx < 0) continue;
                var lines = fileLinesCache.computeIfAbsent(f.getName(), this::readAllLinesLazy);
                if (lines == null || idx >= lines.size()) continue;
                var line = lines.get(idx).strip();
                if (line.isBlank()) continue;

                var obj = JsonUtils.parseObject(line);
                var dateStr = obj.getString("date");
                if (dateStr == null) continue;
                var date = LocalDate.parse(dateStr);
                if (date.isAfter(asOf)) continue;  // 索引与内容不一致时的防御

                var snapshot = obj.getArray("snapshot");
                if (snapshot == null || snapshot.isEmpty()) continue;
                var parsed = parseSnapshot(snapshot);
                if (bestDate == null || date.isAfter(bestDate)
                        || (date.equals(bestDate) && parsed.size() > best.size())) {
                    best = parsed;
                    bestDate = date;
                }
            } catch (Exception e) {
                LOG.warn("Failed to load sector heat asOf {} from {}: {}", asOf, f.getName(), e.getMessage());
            }
        }
        return best;
    }

    /** 每行日期索引：从 JSON 行提取 "date":"YYYY-MM-DD"（解析失败的行标 null，跳过）。 */
    private LocalDate[] indexFileDates(String name) {
        var lines = fileLinesCache.computeIfAbsent(name, this::readAllLinesLazy);
        if (lines == null || lines.isEmpty()) return null;
        var dates = new LocalDate[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            int di = line.indexOf("\"date\":\"");
            if (di < 0) continue;
            int start = di + 8;
            if (start + 10 > line.length()) continue;
            try {
                dates[i] = LocalDate.parse(line.substring(start, start + 10));
            } catch (Exception ignored) {
                // 单行坏数据不拖垮整个文件
            }
        }
        return dates;
    }

    private List<String> readAllLinesLazy(String name) {
        try {
            return Files.readAllLines(marketDir.resolve(name));
        } catch (Exception e) {
            LOG.warn("Failed to read sector file {}: {}", name, e.getMessage());
            return null;
        }
    }

    /** 最后一条 date ≤ asOf 的行下标；无则 -1（文件按交易日追加，从尾部线性扫）。 */
    private static int lastDateAtOrBefore(LocalDate[] dates, LocalDate asOf) {
        for (int i = dates.length - 1; i >= 0; i--) {
            if (dates[i] != null && !dates[i].isAfter(asOf)) return i;
        }
        return -1;
    }

    private String currentSectorSignature() {
        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) return "";
        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null || files.length == 0) return "";
        Arrays.sort(files, Comparator.comparing(java.io.File::getName));
        var sb = new StringBuilder(files.length * 48);
        for (var f : files) {
            sb.append(f.getName()).append(':')
              .append(f.length()).append(':')
              .append(f.lastModified()).append(';');
        }
        return sb.toString();
    }

    private Map<String, SectorEntry> parseSnapshot(JsonArray snapshot) {
        int total = snapshot.size();
        var map = new LinkedHashMap<String, SectorEntry>();

        // 检测格式: 如果多数条目的绝对值 > 1，则是百分比格式
        double sampleSum = 0;
        for (int i = 0; i < Math.min(total, 10); i++) {
            var s = snapshot.getObject(i);
            if (s != null) {
                var v = s.getDouble("changePct");
                if (v != null) sampleSum += Math.abs(v);
            }
        }
        boolean isPercent = (sampleSum / Math.min(total, 10)) > 1.0;

        for (int i = 0; i < total; i++) {
            var obj = snapshot.getObject(i);
            if (obj == null) continue;
            var name = obj.getString("name");
            if (name == null || name.isBlank()) continue;
            var change = obj.getDouble("changePct");
            var leader = obj.getString("leader");
            double changePct = change != null ? change : 0;
            if (isPercent) changePct = changePct / 100.0;
            // 兜底: 如果归一化后绝对值仍 > 0.5，截断（数据异常）
            if (Math.abs(changePct) > 0.5) changePct = 0;
            map.put(name, new SectorEntry(name, changePct,
                total > 0 ? (double) (total - i) / total : 0.5,
                leader != null ? leader : ""));
        }
        return map;
    }

    private SectorEntry findMatchingSector(Map<String, SectorEntry> heat, String tag) {
        // 子串匹配：概念标签 → 板块名
        for (var entry : heat.entrySet()) {
            if (entry.getKey().contains(tag) || tag.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 从 stock_info.jsonl 读取概念标签（优先走内存缓存）。 */
    public List<String> getConceptTags(String code) { return loadConceptTags(code); }
    private List<String> loadConceptTags(String code) {
        // 缓存命中
        var cached = conceptTagsCache.get(code);
        if (cached != null) return cached;

        // 缓存未命中 → 全量加载到缓存
        loadAllConceptTags();
        return conceptTagsCache.getOrDefault(code, List.of());
    }

    /** 全量加载概念标签到内存。线程安全，只加载一次。 */
    private void loadAllConceptTags() {
        if (!conceptTagsCache.isEmpty()) return; // 已加载
        synchronized (this) {
            if (!conceptTagsCache.isEmpty()) return; // double-check
            if (!Files.exists(infoFile)) return;
            try {
                for (String line : Files.readAllLines(infoFile)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    var obj = JsonUtils.parseObject(line);
                    var code = obj.getString("code");
                    if (code == null) continue;
                    var arr = obj.getArray("conceptTags");
                    if (arr == null || arr.isEmpty()) {
                        conceptTagsCache.put(code, List.of());
                        continue;
                    }
                    var tags = new ArrayList<String>();
                    for (int i = 0; i < arr.size(); i++)
                        tags.add(arr.getString(i));
                    conceptTagsCache.put(code, List.copyOf(tags));
                }
                LOG.info("Loaded {} stock concept tags into memory", conceptTagsCache.size());
            } catch (Exception e) {
                LOG.warn("Failed to load concept tags: {}", e.getMessage());
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    public record SectorEntry(String name, double changePct, double rankPercentile, String leader) {}
}
