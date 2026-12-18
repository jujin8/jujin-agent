package com.jujin.agent.migration;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * K 线成交量修复 — 2026-06/07 多个交易日出现 ×100 单元错误
 * （600519 某日 584 万手 vs 常态 5.8 万手）。
 *
 * <p>修复规则（保守）：
 * <ol>
 *   <li>每股用<b>局部中位数</b>（±20 bar 窗口）作为基准——全历史中位数会被
 *       历史量纲不一致（部分文件早期为 ×100 单位）污染，导致漏判</li>
 *   <li>某 bar 成交量 &gt; 20×局部中位数，且 ÷100 后落在 [0.5, 2]×局部中位数 → 判定 ×100 错误</li>
 *   <li>仅对命中 bar 除以 100，其余原样保留（幂等：已修复的 bar 不再命中）</li>
 * </ol>
 */
public final class KLineVolumeFix {

    private static final Logger LOG = LoggerFactory.getLogger(KLineVolumeFix.class);

    private KLineVolumeFix() {}

    public static void main(String[] args) throws Exception {
        run(args.length > 0 ? Path.of(args[0]) : StoragePaths.home());
    }

    public static void run(Path homeDir) throws Exception {
        var klineStore = new KlineStore(homeDir);
        var dir = homeDir.resolve(StoragePaths.MARKET_KLINE).resolve("CN");
        if (!Files.isDirectory(dir)) return;

        int fixedFiles = 0, fixedBars = 0;
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                String fn = p.getFileName().toString();
                if (!fn.endsWith(".bin") || fn.endsWith(".bak")
                    || fn.endsWith("_W.bin") || fn.endsWith("_M.bin")) continue;
                String code = fn.substring(0, fn.length() - 4);

                var bars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
                    java.time.LocalDate.ofEpochDay(0), com.jujin.agent.storage.MarketTime.today().plusDays(1));
                if (bars.size() < 50) continue;
                long[] vols = bars.stream().mapToLong(KLineBar::volume).toArray();

                var corrected = new ArrayList<KLineBar>(bars.size());
                int hits = 0;
                for (int i = 0; i < bars.size(); i++) {
                    var b = bars.get(i);
                    long v = b.volume();
                    double localMedian = localMedian(vols, i, 20);
                    if (localMedian <= 0) continue;
                    if (v > localMedian * 20 && v / 100.0 >= localMedian * 0.5
                        && v / 100.0 <= localMedian * 2.0) {
                        corrected.add(new KlineStore.Bar(b.date(),
                            b.open(), b.high(), b.low(), b.close(), v / 100, b.amount()));
                        hits++;
                    } else {
                        corrected.add(b);
                    }
                }
                if (hits > 0) {
                    klineStore.upsert(corrected, code, Market.CN, KlinePeriod.DAILY);
                    fixedFiles++;
                    fixedBars += hits;
                    LOG.info("fixed {}: {} bars", code, hits);
                }
            }
        }
        LOG.info("KLineVolumeFix done: {} files, {} bars", fixedFiles, fixedBars);
    }

    /** 局部中位数：窗口 [i-half, i+half] 内 >0 成交量的中位数。 */
    private static double localMedian(long[] vols, int i, int half) {
        var w = new java.util.ArrayList<Long>();
        for (int j = Math.max(0, i - half); j <= Math.min(vols.length - 1, i + half); j++) {
            if (vols[j] > 0) w.add(vols[j]);
        }
        if (w.isEmpty()) return 0;
        w.sort(Long::compareTo);
        return w.get(w.size() / 2);
    }
}
