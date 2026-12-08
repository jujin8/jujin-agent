package com.jujin.agent.local.http.setup;

import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.local.market.collect.KlineWindowProgress;
import com.jujin.freeway.ioc.annotation.Inject;

/** 把窗口化回填进度压成 setup 页需要的摘要。 */
public final class DataBackfillSetupSource implements BackfillStatusSource {

    private final DataBackfillService backfill;

    @Inject
    public DataBackfillSetupSource(DataBackfillService backfill) {
        this.backfill = backfill;
    }

    @Override
    public Snapshot snapshot() {
        var p = backfill.loadProgress();
        return new Snapshot(p.status, backfill.isRunning(), p.percent(),
            currentWindow(p), p.updatedAt);
    }

    private static String currentWindow(DataBackfillService.BackfillProgress p) {
        if (p.klineWindows == null || p.klineWindows.isEmpty()) return null;
        KlineWindowProgress chosen = null;
        for (var w : p.klineWindows) {
            if ("running".equals(w.status)) { chosen = w; break; }
        }
        if (chosen == null) {
            for (var w : p.klineWindows) {
                if (!w.done()) { chosen = w; break; }
            }
        }
        if (chosen == null) chosen = p.klineWindows.get(p.klineWindows.size() - 1);
        return chosen.start == null || chosen.end == null
            ? null : chosen.start + " → " + chosen.end;
    }
}
