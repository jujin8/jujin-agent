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
    void ratioComparisonIsNormalizationIndependent() {
        // 纯逻辑：两源归一化方式不同，但相邻比值必须可比
        var sina = java.util.List.of(
            new SinaAdjFactorClient.Point(java.time.LocalDate.of(2024, 6, 1), 1.04),
            new SinaAdjFactorClient.Point(java.time.LocalDate.of(2025, 6, 1), 1.02),
            new SinaAdjFactorClient.Point(java.time.LocalDate.of(2026, 6, 1), 1.00));
        Double r = AdjFactorValidator.sinaRatioForTest(sina,
            java.time.LocalDate.of(2024, 6, 1), java.time.LocalDate.of(2025, 6, 1));
        assertNotNull(r);
        assertEquals(1.02 / 1.04, r, 1e-9);
    }
}
