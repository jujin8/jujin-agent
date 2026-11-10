package com.jujin.agent.market.derive;

import com.jujin.agent.storage.model.SectorDay;

import java.util.ArrayList;
import java.util.List;

/**
 * 板块热度计算 —— **算计**，不是**存取**。
 *
 * <p>2026-11-10 从 `storage.db.SectorCache` 搬出来：它原来是三个静态成员
 * （`computeHeat` / `findHottest` / `HeatScore`）长在缓存实现里，
 * 于是 HTTP 端点为了算个热度，必须 `import ...storage.db.SectorCache`。
 * 阈值、权重这类"业务口径"也就跟着躲在存储层里 —— 与"storage 只管表与读写"直接冲突。
 *
 * <p>移动是纯搬移，算法一字未改（口径调整前请先看回测基线）。
 */
public final class SectorHeat {

    private SectorHeat() {}

    /** 单个板块的热度。 */
    public record HeatScore(String name, int heat, int appearanceDays, double avgChangePct) {}

    /**
     * Compute simple heat score for a sector over a window.
     * Returns a value between 0-100 based on avg change% and frequency in top ranks.
     */
    public static HeatScore computeHeat(List<SectorDay> days, String sectorName) {
        if (days.isEmpty()) return new HeatScore(sectorName, 0, 0, 0);
        double totalChange = 0;
        int appearances = 0;
        for (var day : days) {
            for (var s : day.sectors()) {
                if (sectorName.equals(s.name())) {
                    totalChange += s.changePct();
                    appearances++;
                    break;
                }
            }
        }
        double avgChange = appearances > 0 ? totalChange / appearances : 0;
        double frequency = (double) appearances / days.size();
        // Heat = avg positive change * frequency, normalized to 0-100
        double heat = Math.min(100, Math.max(0,
            (avgChange > 0 ? avgChange * 10 : 0) * frequency));
        return new HeatScore(sectorName, (int) Math.round(heat), appearances,
            Math.round(avgChange * 100.0) / 100.0);
    }

    /** 窗口内最热的 topN 个板块。 */
    public static List<HeatScore> findHottest(List<SectorDay> days, int topN) {
        if (days.isEmpty()) return List.of();
        var names = new ArrayList<String>();
        for (var day : days)
            for (var s : day.sectors())
                if (!names.contains(s.name())) names.add(s.name());
        return names.stream()
            .map(n -> computeHeat(days, n))
            .sorted((a, b) -> Integer.compare(b.heat(), a.heat()))
            .limit(topN)
            .toList();
    }
}
