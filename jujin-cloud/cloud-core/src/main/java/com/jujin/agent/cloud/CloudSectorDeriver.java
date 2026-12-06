package com.jujin.agent.cloud;

import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SectorWritePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从每日全市场快照派生板块快照（source=derived）。
 *
 * <p>Cloud 没有本地板块采集器，且东财 push2 在部分网络不可达；这里用
 * {@code cloud_snapshot} 的成分股日收益 + {@code cloud_stock} 行业/概念，
 * 等权聚合出板块涨跌幅、成分数和领涨股，写回 {@code cloud_sector_snapshot}。
 *
 * <p>口径：涨跌幅为百分比（与东财 f3 一致）；成员少于 2 只的板块跳过。
 */
public final class CloudSectorDeriver implements CloudSectorDerivePort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudSectorDeriver.class);
    private static final int LOOKBACK_DAYS = 30;

    private final MarketSnapshotPort snapshots;
    private final CloudStockClassification classification;
    private final SectorWritePort writer;

    @Inject
    public CloudSectorDeriver(MarketSnapshotPort snapshots,
                              CloudStockClassification classification,
                              SectorWritePort writer) {
        this.snapshots = snapshots;
        this.classification = classification;
        this.writer = writer;
    }

    @Override
    public int derive(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return 0;
        var all = snapshots.getAllChunkMatrices(from.minusDays(LOOKBACK_DAYS), to);
        if (all == null || all.isEmpty()) return 0;
        var dates = new ArrayList<>(all.keySet());
        dates.sort(LocalDate::compareTo);
        int written = 0;
        for (int i = 1; i < dates.size(); i++) {
            var date = dates.get(i);
            if (date.isBefore(from) || date.isAfter(to)) continue;
            var curr = all.get(date);
            var prev = all.get(dates.get(i - 1));
            if (curr == null || prev == null || curr.size() == 0) continue;

            var industries = new LinkedHashMap<String, Acc>();
            var concepts = new LinkedHashMap<String, Acc>();
            for (int c = 0; c < curr.size(); c++) {
                var code = curr.codes()[c];
                double close = curr.close()[c];
                if (close <= 0) continue;
                int p = prev.indexOf(code);
                if (p < 0) continue;
                double prevClose = prev.close()[p];
                if (prevClose <= 0) continue;
                double change = close / prevClose - 1;
                var profile = classification.profile(code).orElse(null);
                if (profile == null) continue;
                var name = profile.name() == null || profile.name().isBlank()
                    ? code : profile.name();
                if (!profile.industry().isBlank()) {
                    industries.computeIfAbsent(profile.industry(), k -> new Acc())
                        .add(code, name, change);
                }
                for (String concept : profile.concepts()) {
                    concepts.computeIfAbsent(concept, k -> new Acc())
                        .add(code, name, change);
                }
            }
            var industryEntries = entries(industries);
            var conceptEntries = entries(concepts);
            writer.append("derived", "industry", date, industryEntries);
            writer.append("derived", "concept", date, conceptEntries);
            written += industryEntries.size() + conceptEntries.size();
        }
        if (written > 0) {
            LOG.info("[cloud] 板块派生完成 [{}, {}]，写入 {} 条", from, to, written);
        }
        return written;
    }

    private static List<SectorEntry> entries(Map<String, Acc> accs) {
        var out = new ArrayList<SectorEntry>();
        accs.forEach((name, acc) -> {
            if (acc.count < 2) return;
            out.add(new SectorEntry(name, acc.sum / acc.count * 100,
                acc.count, acc.leader));
        });
        return List.copyOf(out);
    }

    private static final class Acc {
        double sum;
        int count;
        double best = -Double.MAX_VALUE;
        String leader = "";

        void add(String code, String name, double change) {
            sum += change;
            count++;
            if (change > best) {
                best = change;
                leader = name;
            }
        }
    }
}
