package com.jujin.agent.quant.factor;

import com.jujin.agent.local.storage.db.FinDataStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.ConsensusCache;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.local.market.collect.MarginCache;
import com.jujin.agent.local.storage.db.PayloadStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.local.storage.db.QuoteBars;
import com.jujin.agent.local.market.collect.ValuationCache;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * FactorEngine 金样本 —— 固定输入 → 固定因子值。
 *
 * <p><b>为什么必须有这个测试</b>：{@code FactorEngine} 2158 行、60 个因子，
 * 此前**零测试覆盖**。C 批要把它拆成 loader / calculator / normalizer，
 * 而因子数值一旦漂移，所有策略分、回测基线、评分缓存全部作废 ——
 * 没有这个快照，任何重构都只能靠"看代码觉得对"。
 *
 * <p><b>输入为什么是合成数据</b>：真实行情会让测试依赖外部数据、且随时间变化。
 * 这里用确定性的合成序列（固定公式、固定日期），跑多少次都是同一份输入。
 */
class FactorEngineGoldenTest {

    /** 起始日与样本长度固定 —— 改动即等于换基线，必须显式意识到。 */
    private static final LocalDate START = LocalDate.of(2024, 1, 2);
    private static final int BARS = 300;

    @TempDir
    Path dir;

    /** 供测试播种财报用（engine() 里装配）。 */
    private FinDataStore fundStore;

    private static Database db(Path file) {
        return Database.create(PoolConfig.defaults(
            com.jujin.agent.config.StoragePaths.sqliteUrl(file), "sqlite", ""));
    }

    /** 与生产同构的装配，只是库落在临时目录。 */
    private FactorEngine engine(QuoteBars[] out) throws Exception {
        Files.createDirectories(dir);
        var bars = new QuoteBars(db(dir.resolve("quote.db")));
        out[0] = bars;
        var adj = new AdjFactorStore(bars);
        var kline = new KlineStore(adj, bars);
        var fundDb = db(dir.resolve("fundamental.db"));
        // 财报表由公开库迁移器建（与生产同一份 DDL），否则基本面因子全缺
        PublicDatabases.migrate(fundDb, com.jujin.agent.config.StoragePaths.DB_FUNDAMENTAL);
        var pb = new PublicDatabases(null, dir);
        var store = new PayloadStore(pb);
        var engine = new FactorEngine(kline, fundStore = new FinDataStore(fundDb), null, adj,
            new ConsensusCache(store), new MarginCache(store), new ValuationCache(store));
        engine.setCacheOnly(true);
        return engine;
    }

    /** 四期确定性财报 —— 有同比、有毛利，够把成长/质量类因子跑出非中性值。 */
    private static void seedFundamentals(FinDataStore store) {
        store.upsert("TEST01", List.of(
            fin("2024-03-31", "2024-04-28", 4.6e10, 18.0, 2.4e10, 15.0, 91.0, 52.0, 12.0),
            fin("2024-06-30", "2024-08-25", 5.1e10, 20.5, 2.7e10, 17.5, 91.4, 52.9, 12.8),
            fin("2024-09-30", "2024-10-27", 5.6e10, 22.0, 3.0e10, 19.0, 91.7, 53.6, 13.5),
            fin("2024-12-31", "2025-03-25", 6.2e10, 23.4, 3.4e10, 21.2, 92.0, 54.4, 14.1)));
    }

    private static com.jujin.agent.storage.model.FinIndicator fin(
            String report, String notice, double rev, double revYoy, double np, double npYoy,
            double gross, double net, double roe) {
        return new com.jujin.agent.storage.model.FinIndicator(
            report, notice, "Q", rev, revYoy, np, npYoy, gross, net, roe,
            roe / 2, np / 1.2e9, rev / 3.2e9, 18.0, 1.15, 6.2, 1.7e11, 1.4e11);
    }

    /** 确定性合成序列：正弦 + 缓升，量能带周期扰动。 */
    private static List<KlineStore.Bar> syntheticBars() {
        var list = new ArrayList<KlineStore.Bar>(BARS);
        var d = START;
        for (int i = 0; i < BARS; i++) {
            while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
                d = d.plusDays(1);
            }
            double close = 100 + 10 * Math.sin(i / 7.0) + 0.05 * i;
            double open = close * 0.995;
            double high = close * 1.012;
            double low = close * 0.988;
            long vol = 1_000_000L + (i % 17) * 10_000L;
            list.add(new KlineStore.Bar(d,
                BigDecimal.valueOf(open), BigDecimal.valueOf(high), BigDecimal.valueOf(low),
                BigDecimal.valueOf(close), vol, BigDecimal.valueOf(close * vol)));
            d = d.plusDays(1);
        }
        return list;
    }

    /**
     * 金样本基线 —— **当前实现的因子数值快照**。
     *
     * <p>更新方式：把 {@code golden.print=true} 传给测试（{@code -Dgolden.print=true}），
     * 会打印可直接粘贴的基线。改动这个表等于声明"因子数值有意变化"，
     * 必须同时考虑 {@code PrecomputedFactorStore.DATA_VERSION} 是否需要 bump ——
     * 否则旧缓存会继续返回改动前的值。
     *
     * <p>覆盖面 41/52：缺的 11 个不是漏了 ——
     * {@code MACD_DIF/RSI/BOLL_PCT_B} 由 {@code TechPrecomputeService} 独立算入
     * {@code tech_indicators}，不在本类；其余 8 个需要年报/一致预期/两融数据。
     */
    private static final String BASELINE = """
        ACCUMULATION=53.999213
        AIGU_BASE=0.0
        AIGU_BEAR=30.0
        AIGU_PULLBACK=55.0
        AIGU_STRIKE=15.0
        ANOMALY=20.0
        ASSET_TURNOVER=14.640523
        BEAR_STRIKE=50.0
        BIDIR_DIVERGE=50.0
        CASH_QUALITY=12.4
        CONSOL_ZONE=20.0
        COUNTER_STRIKE=5.0
        CURRENT_RATIO=38.333333
        DEBT=18.0
        DIVIDEND=100.0
        EFFECTIVE_VOLUME=63.593273
        GROSS_MARGIN=100.0
        HORIZON_DIST=45.461142
        MOMENTUM=27.577736
        MOMENTUM_ACCEL=41.465819
        MOMENTUM_CLIMAX=0.0
        NET_MARGIN=100.0
        PATTERN_123=29.456228
        PB=100.0
        PE=0.0
        PEG=7.396835
        PRICE52W=38.646571
        PS=9.483043
        REL_MOMENTUM=27.577736
        REVENUE_SCALE=77.462535
        REVERSAL=15.875622
        ROADMAP=35.0
        ROE=45.0
        SELLER_OVERHANG=33.355964
        STABILITY=36.327225
        TRUE_PROFIT=12.4
        VOLUME=34.473725
        VOLUME_STRUCTURE=22.2
        VOL_PRICE_DIR=50.315389
        VOL_UNIFORM=100.0
        WAVE_POSITION=60.0
        """;

    private static java.util.Map<String, Double> baseline() {
        var m = new java.util.LinkedHashMap<String, Double>();
        BASELINE.lines().filter(l -> !l.isBlank()).forEach(l -> {
            var kv = l.strip().split("=", 2);
            m.put(kv[0], Double.parseDouble(kv[1]));
        });
        return m;
    }

    @Test
    void goldenFactors() throws Exception {
        var holder = new QuoteBars[1];
        var engine = engine(holder);
        seedFundamentals(fundStore);
        holder[0].upsert(syntheticBars(), "TEST01", Market.CN, "D", false);

        var bars = syntheticBars();
        var asOf = bars.get(bars.size() - 1).date();
        var f = engine.compute(StockIdentity.of("TEST01", Market.CN), asOf);

        var expected = baseline();
        var present = java.util.Arrays.stream(Factor.values()).filter(f::has)
            .map(Enum::name).sorted().toList();

        if (Boolean.getBoolean("golden.print")) {
            present.forEach(n -> System.out.println(
                n + "=" + Math.round(f.get(Factor.valueOf(n)) * 1e6) / 1e6));
            return;
        }

        // 1) 因子集合必须一致：多一个（新因子）或少一个（数据依赖被改）都要显式确认
        assertEquals(expected.keySet().stream().sorted().toList(), present,
            "因子集合变化 —— 若是有意改动，请用 -Dgolden.print=true 重新生成基线");

        // 2) 数值逐项比对（容差 1e-5：基线按 1e-6 四舍五入过）
        for (var e : expected.entrySet()) {
            assertEquals(e.getValue(), f.get(Factor.valueOf(e.getKey())), 1e-5,
                "因子 " + e.getKey() + " 数值漂移 —— 若是有意改动，请重新生成基线并评估 DATA_VERSION");
        }
    }

    /** 同一输入必须给出同一结果 —— 金样本的前提。 */
    @Test
    void isDeterministic() throws Exception {
        var b1 = new QuoteBars[1];
        var e1 = engine(b1);
        seedFundamentals(fundStore);
        b1[0].upsert(syntheticBars(), "TEST01", Market.CN, "D", false);
        var bars = syntheticBars();
        var asOf = bars.get(bars.size() - 1).date();
        var first = e1.compute(StockIdentity.of("TEST01", Market.CN), asOf);

        var again = e1.compute(StockIdentity.of("TEST01", Market.CN), asOf);

        for (var k : Factor.values()) {
            if (!first.has(k)) continue;
            assertEquals(first.get(k), again.get(k), 0.0, "同一输入两次计算结果不一致: " + k);
        }
    }
}
