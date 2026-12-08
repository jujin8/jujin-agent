package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * L0 守门自身的测试 —— **一个从不报警的检查毫无价值**。
 *
 * <p>所以这里放入明确的坏数据（OHLC 关系破坏、量单位错 100 倍、复权因子倒退），
 * 断言每一条都能被抓到；干净数据必须全绿。
 */
class DataL0CheckTest {

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public <T> T resolve(SymbolSpec<T> spec) { return spec.defaultValue(); }
            @Override public String expand(String input) { return input; }
        };
    }

    private PublicDatabases dbs(Path dir) {
        var d = new PublicDatabases(symbols(), dir);
        d.bootstrapAll();
        return d;
    }

    /** 干净数据 → 全绿。 */
    @Test
    void cleanDataPasses(@TempDir Path dir) {
        var dbs = dbs(dir);
        // 100 手 × 100 股 × 均价 9.5 ≈ 95,000 元 = 9.5 万元（单位正确）
        new QuoteBars(dbs).upsert(List.of(bar(10.0, 10.0, 9.0, 10.0, 100L, 9.5)),
            "600519", Market.CN, "D", false);
        var report = new DataL0Check(dbs).check();
        assertTrue(report.ok(), report.summary());
    }

    /** OHLC 关系被破坏（low 高于 close）→ 必须报。 */
    @Test
    void brokenOhlcIsCaught(@TempDir Path dir) {
        var dbs = dbs(dir);
        // low=11 > close=10：明显不合理
        new QuoteBars(dbs).upsert(List.of(bar(10.0, 12.0, 11.0, 10.0, 100L, 10.0)),
            "600519", Market.CN, "D", false);
        var report = new DataL0Check(dbs).check();
        assertFalse(report.ok());
        assertEquals(1L, report.violations().get("行情: OHLC 关系"), report.summary());
    }

    /** 量单位错 100 倍（amt = 量×价，而不是 ×100）→ 必须报。 */
    @Test
    void volumeUnitMismatchIsCaught(@TempDir Path dir) {
        var dbs = dbs(dir);
        var bars = new QuoteBars(dbs);
        // 均价 10、量 1000 手，正确成交额 = 100 万元；这里给 10,000 万元（差 100 倍）
        bars.upsert(List.of(bar(10.0, 10.0, 10.0, 10.0, 1000L, 10_000)),
            "688008", Market.CN, "D", false);
        var report = new DataL0Check(dbs).check();
        assertFalse(report.ok());
        assertEquals(1L, report.violations().get("行情: 量单位不一致"), report.summary());
    }

    /** 累计复权因子倒退 → 必须报（因子只能单调不减）。 */
    @Test
    void shrinkingAdjFactorIsCaught(@TempDir Path dir) {
        var dbs = dbs(dir);
        var bars = new QuoteBars(dbs);
        bars.replaceAdjFactors("600519", List.of(
            new QuoteBars.FactorPoint(LocalDate.of(2026, 1, 1), 1.5),
            new QuoteBars.FactorPoint(LocalDate.of(2026, 6, 1), 1.2)));   // 倒退
        var report = new DataL0Check(dbs).check();
        assertFalse(report.ok());
        assertEquals(1L, report.violations().get("复权: 累计因子倒退"), report.summary());
    }

    /** 指数点位是浮点合成值，千分之一级 h<max(o,c) 舍入差不能判成个股写坏。 */
    @Test
    void indexRoundingDoesNotFlagOhlc(@TempDir Path dir) {
        var dbs = dbs(dir);
        var bars = new QuoteBars(dbs);
        bars.upsert(List.of(bar(10.0, 10.0, 9.0, 10.0, 100L, 9.5)),
            "600519", Market.CN, "D", false);
        // 真实 000016 的形态：high 2261.99 < open 2261.993（浮点舍入）
        bars.upsert(List.of(bar(2261.993, 2261.99, 2202.21, 2227.952, 0L, 0)),
            "000016", Market.CN, "D", true);
        var report = new DataL0Check(dbs).check();
        assertTrue(report.ok(), report.summary());
    }

    private static KLineBar bar(double o, double h, double l, double c, long v, double amt) {
        return new KlineStore.Bar(LocalDate.of(2026, 11, 5),
            BigDecimal.valueOf(o), BigDecimal.valueOf(h), BigDecimal.valueOf(l),
            BigDecimal.valueOf(c), v, BigDecimal.valueOf(amt));
    }
}
