package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.local.market.collect.KlineWindowProgress;
import com.jujin.agent.local.market.health.DataReadinessChecker;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 数据运维 DTO 的**口径** —— 覆盖率四舍五入、缺口截断、可空字段。
 *
 * <p>这些数字直接决定运维看什么：口径与旧 `toJson` 不一致，面板会静默偏一层。
 */
class DataOpsViewsTest {

    private static DataReadinessChecker.Summary summary(int total) {
        return new DataReadinessChecker.Summary(
            total, 900, 800, 950, 700, 600, 500, 550, 400, 300, 200, 150, 100, 80, 60,
            Map.of("eastmoney", 10));
    }

    @Test
    void readinessComputesCoverageAndCountsGaps() {
        var gaps = new DataReadinessChecker.GapList(
            List.of("600001"), List.of(), List.of("600002", "600003"), List.of(), List.of());
        var report = new DataReadinessChecker.ReadinessReport(
            summary(1000), gaps, LocalDate.of(2026, 11, 19));

        var view = MarketDataHandlers.readinessView(report);

        assertEquals("2026-11-19", view.checkDate());
        assertEquals(1000, view.summary().totalStocks());
        // 900/1000 = 90.0；800/1000 = 80.0；600/1000 = 60.0
        assertEquals(90.0, view.summary().coverage().kline(), 0.001);
        assertEquals(80.0, view.summary().coverage().klineEnough120(), 0.001);
        assertEquals(60.0, view.summary().coverage().fundamentals(), 0.001);
        assertEquals(1, view.gaps().gapCounts().get("noKline"));
        assertEquals(2, view.gaps().gapCounts().get("noFundamentals"));
        assertEquals(0, view.gaps().gapCounts().get("noNews"));
    }

    /** totalStocks=0 时没有 coverage（不是 0%）。 */
    @Test
    void zeroStocksHasNoCoverage() {
        var report = new DataReadinessChecker.ReadinessReport(
            summary(0), new DataReadinessChecker.GapList(
                List.of(), List.of(), List.of(), List.of(), List.of()),
            LocalDate.of(2026, 11, 19));
        assertNull(MarketDataHandlers.readinessView(report).summary().coverage());
    }

    /** 缺口最多列 20 条，第 21 条起收成一行说明。 */
    @Test
    void gapsAreTruncatedAtTwenty() {
        var many = new ArrayList<String>();
        for (int i = 0; i < 25; i++) many.add("6000" + String.format("%02d", i));
        var report = new DataReadinessChecker.ReadinessReport(
            summary(1000), new DataReadinessChecker.GapList(
                many, List.of(), List.of(), List.of(), List.of()),
            LocalDate.of(2026, 11, 19));

        var gaps = MarketDataHandlers.readinessView(report).gaps();
        assertEquals(21, gaps.noKline().size(), "20 条 + 1 行省略");
        assertEquals("… (5 more)", gaps.noKline().get(20));
        assertEquals(25, gaps.gapCounts().get("noKline"), "计数仍是真实总数");
    }

    /** 回填进度：阶段按名字索引，running 只有查进度时才有。 */
    @Test
    void backfillMapsPhasesByName() {
        var p = new DataBackfillService.BackfillProgress();
        p.status = "running";
        p.startedAt = "2026-11-19T02:00:00Z";
        p.floorDate = "2015-01-01";
        p.windowDays = 730;
        var w = new KlineWindowProgress();
        w.start = "2025-11-20";
        w.end = "2026-11-19";
        w.status = "running";
        w.completed = 3;
        w.total = 10;
        w.skipped = 1;
        w.failed = 1;
        w.cursor = "600519";
        p.klineWindows.add(w);
        var phase = new DataBackfillService.PhaseProgress();
        phase.status = "running";
        phase.completed = 3;
        phase.total = 10;
        phase.errors.add("600001: timeout");
        p.phases.put("kline", phase);

        var view = MarketDataHandlers.backfillView(p, true);

        assertEquals("running", view.status());
        assertTrue(view.running());
        assertEquals(3, view.phases().get("kline").completed());
        assertEquals(List.of("600001: timeout"), view.phases().get("kline").errors());
        assertEquals(1, view.windows().size());
        assertEquals("600519", view.windows().get(0).cursor());
        assertEquals("2015-01-01", view.floorDate());
        assertEquals(50, view.percent(), "已处理 5/10");
        assertEquals(Boolean.TRUE, MarketDataHandlers.backfillView(p, true).running(),
            "启动接口也返回 running=true，客户端据此开始轮询");
    }
}
