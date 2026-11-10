package com.jujin.agent.abilities.support.ledger;

import com.jujin.agent.storage.Market;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 基准解析 —— 守住一个**静默错**：
 *
 * <p>老决策（从 memory 导入的）没有 strategy，基准拿不到时曾经返回 null，
 * 回填逻辑就让 `benchRet = 0`，于是 `excess = ret - 0 = ret`。
 * 实测 66 条账本全出现"超额恰好等于绝对收益"的假数据 —— 编译、单测、日志都不报。
 */
class LedgerBenchmarkTest {

    /** 无策略时必须退到市场默认，不能返回 null（否则超额=绝对收益）。 */
    @Test
    void unknownStrategyFallsBackToMarketBenchmark() {
        assertEquals("000300", LedgerBackfill.benchmarkFor(null, Market.CN));
    }

    /** 港股/美股没有指数数据时必须**明确为 null**，而不是编一个基准。 */
    @Test
    void marketsWithoutIndexDataReturnNull() {
        assertNull(LedgerBackfill.benchmarkFor(null, Market.HK));
        assertNull(LedgerBackfill.benchmarkFor(null, Market.US));
    }

    /** 策略自带基准优先（不能被默认值覆盖）。 */
    @Test
    void strategyBenchmarkWins() {
        var p = new MomentumPlugin();
        String own = p.benchmarkCode();
        assertNotNull(own, "momentum 必须自带基准");
        assertNotEquals("000300", own, "否则这条测试证明不了优先级");
        assertEquals(own, LedgerBackfill.benchmarkFor(p, Market.CN));
    }
}
