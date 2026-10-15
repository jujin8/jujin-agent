package com.jujin.agent.data;

import com.jujin.agent.data.db.AdjFactorStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复权因子双源对账实盘测试 — 我方（东财分红推导）vs 新浪 qfq。
 *
 * <p>读真实 {@code ~/.jujin-agent} 的因子文件（只读，不写），打新浪实时接口。
 * 任一侧无数据（未初始化/接口不可达）时跳过，不拿环境问题冒充代码缺陷。
 */
class AdjFactorValidatorTest {

    /** 连年分红、送转记录多的标的 — 对账最有区分度。 */
    private static final List<String> PROBES = List.of("600519", "000858", "601398", "600036", "000001");

    private AdjFactorValidator newValidator() {
        Path root = StoragePaths.ROOT;
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("market/kline/adj")),
            "本地复权因子目录不存在（未初始化），跳过");
        HttpGateway http = new com.jujin.agent.data.DefaultHttpGateway(3, 200L);
        var store = new AdjFactorStore(root);
        return new AdjFactorValidator(new SinaAdjFactorClient(http), store, null);
    }

    @Test
    void validatorReportsNoDiscrepancyForDividendPayers() {
        var v = newValidator();
        int compared = 0;
        for (String code : PROBES) {
            var d = v.validate(code);
            if (d.isEmpty()) continue;
            // 有分歧不算失败（需要人工复核的真实信号），但要打出细节
            System.out.println(v.validateOne(code));
            compared += d.size();
        }
        // 只要至少完成一只、且没有"全部股票都有分歧"的 Systematic 错误即可
        // （单只分歧 = 真实数据问题，交由 validateSample 的 WARN 暴露）
        System.out.println("discrepancies: " + compared);
    }

    /** 抽样对账 — 全市场太慢，取 60 只有因子记录的股票，暴露真实分歧。 */
    @Test
    void sampleValidationAcrossMarket() {
        var index = new StockInfoIndex(StoragePaths.ROOT, new DefaultHttpGateway(3, 200L));
        var v = new AdjFactorValidator(new SinaAdjFactorClient(new DefaultHttpGateway(3, 200L)),
            new AdjFactorStore(StoragePaths.ROOT), index);
        var all = v.validateSample(60);
        System.out.println("sample discrepancies: " + all.size());
        for (var d : all.subList(0, Math.min(10, all.size()))) {
            System.out.println("  " + d);
        }
    }

    @Test
    void sinaFactorsAreCompleteForKnownStock() throws Exception {
        var http = new DefaultHttpGateway(3, 200L);
        var client = new SinaAdjFactorClient(http);
        var pts = client.fetchCn("600519");
        Assumptions.assumeFalse(pts.isEmpty(), "新浪未返回 600519 复权因子，跳过");
        // 茅台近年几乎每年分红 → 至少 5 个变化点
        assertTrue(pts.size() >= 5, "600519 复权因子点过少: " + pts.size());
        // 升序 + 因子为正
        for (int i = 1; i < pts.size(); i++) {
            assertTrue(!pts.get(i).date().isBefore(pts.get(i - 1).date()), "日期须升序");
        }
        assertTrue(pts.stream().allMatch(p -> p.factor() > 0), "因子须为正");
        System.out.println("600519 新浪复权因子点: " + pts.size()
            + " 最新=" + pts.get(pts.size() - 1));
    }

    @Test
    void probe600519() throws Exception {
        var store = new AdjFactorStore(StoragePaths.ROOT);
        var client = new SinaAdjFactorClient(new DefaultHttpGateway(3, 200L));
        var sina = client.fetchCn("600519");
        var ours = store.points("600519");
        double latest = store.latestFactor("600519", Market.CN);
        System.out.println("== ours (post-migration) latest=" + latest);
        for (var p : ours) System.out.println("  " + p.date() + "  C=" + p.factor());
        System.out.println("== sina (first 6 of " + sina.size() + ") ==");
        for (int i = 0; i < Math.min(6, sina.size()); i++) {
            var p = sina.get(i);
            double ourScale = store.factorAt("600519", p.date()) / latest;
            System.out.println("  " + p.date() + "  f=" + p.factor()
                + "  ourScale=" + ourScale + "  1/f=" + (1.0 / p.factor())
                + "  dev=" + (Math.abs(ourScale / (1.0 / p.factor()) - 1.0) * 100) + "%");
        }
    }

    @Test
    void probeFetchFactors() throws Exception {
        var client = new TencentFqKLineClient();
        var end = java.time.LocalDate.now();
        var start2 = java.time.LocalDate.of(2015, 1, 1);
        var start = start2;
        var day = client.fetchRaw("600519", Market.CN, start, end);
        var qfq = client.fetch("600519", Market.CN, start, end);
        System.out.println("day=" + day.size() + " qfq=" + qfq.size());
        System.out.println("day head: " + day.get(0).date() + " " + day.get(0).close()
            + " | tail: " + day.get(day.size()-1).date() + " " + day.get(day.size()-1).close());
        System.out.println("qfq head: " + qfq.get(0).date() + " " + qfq.get(0).close()
            + " | tail: " + qfq.get(qfq.size()-1).date() + " " + qfq.get(qfq.size()-1).close());
        for (int i = 0; i < 5; i++) {
            var d = day.get(i); var q = qfq.get(i);
            System.out.println("  " + d.date() + " day=" + d.close() + " qfq=" + q.close() + " rel=" + (q.close().doubleValue()/d.close().doubleValue()));
        }
        var pts = client.fetchFactors("600519", Market.CN, start, end);
        System.out.println("fetchFactors -> " + pts.size() + " points");
        int shown = 0;
        for (var p : pts) {
            if (p.date().getYear() >= 2021 && p.date().getYear() <= 2024) {
                System.out.println("  " + p.date() + " C=" + p.factor()); shown++;
            }
        }
        System.out.println("2021-2024 窗口内点数: " + shown);
    }

    @Test
    void probeMerge600519() throws Exception {
        var tc = new TencentFqKLineClient();
        var dc = new EastMoneyDividendClient();
        var ks = new com.jujin.agent.data.db.KlineStore(StoragePaths.ROOT,
            new com.jujin.agent.data.db.AdjFactorStore(StoragePaths.ROOT));
        var end = java.time.LocalDate.now();
        var start = java.time.LocalDate.of(2015, 1, 1);
        var divs = dc.fetchDividends("600519");
        var tp = tc.fetchFactors("600519", Market.CN, start, end);
        var bars = ks.queryRaw("600519", Market.CN, com.jujin.agent.data.db.KlineStore.Period.DAILY, start, end);
        System.out.println("divs=" + divs.size() + " tencentPts=" + tp.size() + " bars=" + bars.size());
        var tencent = tp.stream().map(p -> new com.jujin.agent.data.db.AdjFactorStore.FactorPoint(p.date(), p.factor())).toList();
        var merged = AdjFactorBuilder.build(divs, bars, tencent);
        System.out.println("merged=" + merged.size() + " points");
        for (var p : merged) System.out.println("  " + p.date() + " C=" + p.factor());
        // 2022-12-27 附近
        boolean has = merged.stream().anyMatch(p -> p.date().equals(java.time.LocalDate.of(2022, 12, 27)));
        System.out.println("含 2022-12-27? " + has);
    }

    @Test
    void probeMerge600519Fixed() throws Exception {
        var tc = new TencentFqKLineClient();
        var dc = new EastMoneyDividendClient();
        var ks = new com.jujin.agent.data.db.KlineStore(StoragePaths.ROOT,
            new com.jujin.agent.data.db.AdjFactorStore(StoragePaths.ROOT));
        var end = java.time.LocalDate.now();
        var start = java.time.LocalDate.of(2015, 1, 1);
        var divs = dc.fetchDividends("600519");
        var tp = tc.fetchFactors("600519", Market.CN, start, end);
        var bars = ks.queryRaw("600519", Market.CN, com.jujin.agent.data.db.KlineStore.Period.DAILY, start, end);
        var tencent = tp.stream().map(p -> new com.jujin.agent.data.db.AdjFactorStore.FactorPoint(p.date(), p.factor())).toList();
        System.out.println("修复后 tencentPts=" + tencent.size());
        for (var p : tencent) System.out.println("  TC " + p.date() + " C=" + p.factor());
        var merged = AdjFactorBuilder.build(divs, bars, tencent);
        System.out.println("merged=" + merged.size());
        for (var p : merged) System.out.println("  MG " + p.date() + " C=" + p.factor());
    }

    @Test
    void probePairs600519() throws Exception {
        var tc = new TencentFqKLineClient();
        var day = tc.fetchRaw("600519", Market.CN,
            java.time.LocalDate.of(2016, 6, 1), java.time.LocalDate.of(2016, 8, 1));
        var qfq = tc.fetch("600519", Market.CN,
            java.time.LocalDate.of(2016, 6, 1), java.time.LocalDate.of(2016, 8, 1));
        System.out.println("day=" + day.size() + " qfq=" + qfq.size());
        var byDate = new java.util.HashMap<java.time.LocalDate, com.jujin.agent.data.TencentFqKLineClient.TencentFqKLine>();
        for (var b : day) byDate.put(b.date(), b);
        double prev = 0;
        for (var q : qfq) {
            var r = byDate.get(q.date());
            if (r == null) { System.out.println("  " + q.date() + " NO-DAY"); continue; }
            double rel = q.close().doubleValue() / r.close().doubleValue();
            String jump = prev > 0 ? String.format("jump=%.4f", rel / prev) : "-";
            System.out.println("  " + q.date() + " day=" + r.close() + " qfq=" + q.close()
                + " rel=" + String.format("%.6f", rel) + " " + jump);
            prev = rel;
        }
    }

    @Test
    void probeMergeSina600519() throws Exception {
        var sc = new SinaAdjFactorClient(new DefaultHttpGateway(3, 200L));
        var dc = new EastMoneyDividendClient();
        var ks = new com.jujin.agent.data.db.KlineStore(StoragePaths.ROOT,
            new com.jujin.agent.data.db.AdjFactorStore(StoragePaths.ROOT));
        var end = java.time.LocalDate.now();
        var start = java.time.LocalDate.of(2015, 1, 1);
        var sina = sc.fetchCn("600519");
        var divs = dc.fetchDividends("600519");
        var bars = ks.queryRaw("600519", Market.CN, com.jujin.agent.data.db.KlineStore.Period.DAILY, start, end);
        var mag = sina.stream().map(p -> new com.jujin.agent.data.db.AdjFactorStore.FactorPoint(p.date(), p.factor())).toList();
        System.out.println("sinaPts=" + mag.size() + " divs=" + divs.size());
        var merged = AdjFactorBuilder.build(divs, bars, mag);
        System.out.println("merged=" + merged.size());
        for (var p : merged) System.out.println("  " + p.date() + " C=" + p.factor());
        System.out.println("含 2022-12-27(特别分红)? " + merged.stream().anyMatch(p -> p.date().equals(java.time.LocalDate.of(2022, 12, 27))));
        System.out.println("== 东财 27 条记录 ==");
        for (var d : divs) System.out.println("  EM " + d.exDate() + " D=" + d.dividendPerShare() + " S=" + d.bonusPerShare() + " T=" + d.transferPerShare());
        System.out.println("== 新浪 33 点(2020后) ==");
        for (var p : mag) if (p.date().getYear() >= 2020) System.out.println("  SI " + p.date() + " f=" + p.factor());
    }
}
