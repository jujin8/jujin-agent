package com.jujin.agent.quant.factor;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.agent.storage.model.SectorEntry;

/**
 * 板块热度服务 — 从 sector JSONL 快照中读取各板块涨跌幅，
 * 匹配股票的概念标签，提供板块热度打分。
 *
 * <p>用于动量评分中给个股叠加板块热度加权：
 * {@code momentum_adj = momentum_raw * (1 + sectorHeat * 0.3)}
 */
public final class SectorHeatService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorHeatService.class);

    private final SectorHistoryPort history;

    /** 板块热度缓存：板块名 → SectorEntry。TTL 由调用方控制。 */
    private volatile Map<String, SectorEntry> heatCache;
    private volatile LocalDate heatDate;
    private volatile String heatCacheSignature;
    private volatile boolean frozen;

    /** 板块热度因子缓存: code → 匹配结果。绑定 heatDate，板块快照更新时整体失效。 */
    private final ConcurrentHashMap<String, Double> heatFactorCache = new ConcurrentHashMap<>();
    private volatile LocalDate heatFactorCacheDate;

    // ── asOf 历史快照（回测/预计算前视防护） ──────────────────────
    /** asOf → 合并后的历史板块热度（有界窗口，预计算按日顺序访问）。 */
    private final ConcurrentHashMap<LocalDate, Map<String, SectorEntry>> heatAsOfCache = new ConcurrentHashMap<>();
    /** asOf|code → 匹配结果（有界，随 heatAsOfCache 窗口清理）。 */
    private final ConcurrentHashMap<String, Double> heatFactorCacheAsOf = new ConcurrentHashMap<>();
    private static final int ASOF_WINDOW_DAYS = 40;

    /** 板块快照来源（2026-11-06 起是 `snapshot.db.sector_snapshot`，不再扫文件）。 */
    private final com.jujin.agent.storage.port.SectorPort sectorCache;

    @Inject
    public SectorHeatService(com.jujin.agent.storage.port.SectorPort sectorCache,
                             SectorHistoryPort history) {
        this.sectorCache = sectorCache;
        this.history = history;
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
        Map<String, SectorEntry> heat = heatAsOfCache.computeIfAbsent(asOf, history::loadAsOf);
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
        var tags = history.conceptTags(code);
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
        var heat = asOf == null ? getLatestHeat() : heatAsOfCache.computeIfAbsent(asOf, history::loadAsOf);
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

    /**
     * 加载板块热度底表：每个 (source, type) 取**最新一天**的快照，选日期最新且条目最多的那组。
     *
     * <p>原实现扫 `market/sectors/*.jsonl`；2026-11-06 起数据在 `snapshot.db.sector_snapshot`，
     * 这里改成按 (source,type) 查最新一天 —— 语义不变（最新且最全的那一组），成本更低。
     */
    private Map<String, SectorEntry> loadHeat() {
        if (sectorCache == null) return Map.of();
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;
        for (var pair : sectorCache.distinctSources()) {
            var days = sectorCache.query(pair[0], pair[1], null, null);   // 日期降序
            if (days.isEmpty()) continue;
            var day = days.get(0);                                        // 最新一天
            if (day.sectors().isEmpty()) continue;
            var parsed = toEntries(day.sectors());
            if (bestDate == null || day.date().isAfter(bestDate)
                || (day.date().equals(bestDate) && parsed.size() > best.size())) {
                best = parsed;
                bestDate = day.date();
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
        } else {
            LOG.warn("Sector heat NOT loaded - sector_snapshot 为空");
        }
        return heatCache != null ? heatCache : Map.of();
    }

    /** 库里的板块条目 → 热度底表（rankPercentile 按涨跌幅排名折算）。 */
    private Map<String, SectorEntry> toEntries(List<com.jujin.agent.storage.model.SectorEntry> list) {
        var sorted = new ArrayList<>(list);
        sorted.sort((a, b) -> Double.compare(b.changePct(), a.changePct()));
        int n = sorted.size();
        var map = new LinkedHashMap<String, SectorEntry>();
        for (int i = 0; i < n; i++) {
            var e = sorted.get(i);
            double pct = n <= 1 ? 1.0 : 1.0 - (double) i / (n - 1);   // 第 1 名 = 1.0
            map.put(e.name(), new SectorEntry(e.name(), e.changePct(), pct, e.leader()));
        }
        return map;
    }

    /** 板块目录文件签名 — 仅 stat，不读内容；文件增删/变化时返回不同值。 */
    /** 板块快照数据签名（文件名:大小:mtime 拼接）— 供外部作因子数据依赖指纹。 */
    public String sectorSignature() {
        return currentSectorSignature();
    }

    /** 板块数据签名 —— 改从库取（行数 + 最新日期），库更新即刻反映。 */
    private String currentSectorSignature() {
        return sectorCache == null ? "" : sectorCache.signature();
    }

    private SectorEntry findMatchingSector(Map<String, SectorEntry> heat, String tag) {
        for (var entry : heat.entrySet()) {
            if (entry.getKey().contains(tag) || tag.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 从历史数据端口读取概念标签（适配器负责缓存）。 */
    public List<String> getConceptTags(String code) { return history.conceptTags(code); }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    public record SectorEntry(String name, double changePct, double rankPercentile, String leader) {}
}
