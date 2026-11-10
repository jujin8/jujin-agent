package com.jujin.agent.quant.contract;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `TradeParams.withHoldCap` —— 回测接口 `topN` 的落点。
 *
 * <p>它一次复制 40 个字段，**错一位就是静默的语义漂移**（止损变止盈这种事不会报错）。
 * 所以这里用反射逐字段比对：除了 intentionally 改的两个，其余必须一模一样。
 */
class StrategyParamsHoldCapTest {

    /** 只有 topN/holdCount 变，其余 40 个字段逐位相同。 */
    @Test
    void onlyHoldAndPoolChange() throws Exception {
        var base = StrategyParams.momentum().trade();
        var capped = base.withHoldCap(3);

        for (var c : StrategyParams.TradeParams.class.getRecordComponents()) {
            String name = c.getName();
            if (name.equals("topN") || name.equals("holdCount")) continue;
            assertEquals(c.getAccessor().invoke(base), c.getAccessor().invoke(capped),
                "字段 " + name + " 不该被 withHoldCap 改动");
        }
        assertEquals(3, capped.holdCount(), "持仓上限收到 3");
        assertEquals(3, capped.topN(), "选股池同步收窄（池比持仓还窄没意义）");
    }

    /** 传得比默认更宽 → 策略不会被"放开"（择时 targetCount 才是真上限，这里只是不收紧）。 */
    @Test
    void largerCapIsANoOp() {
        var base = StrategyParams.momentum().trade();
        var wide = base.withHoldCap(999);

        assertEquals(base.holdCount(), wide.holdCount());
        assertEquals(base.topN(), wide.topN());
    }

    /** cap ≤ 0 表示"不覆盖"，必须原样返回（而不是把 holdCount 变成 0 = 永不建仓）。 */
    @Test
    void nonPositiveCapLeavesParamsUntouched() {
        var base = StrategyParams.value().trade();
        assertSame(base, base.withHoldCap(0));
        assertSame(base, base.withHoldCap(-5));
    }

    /** 每个注册策略都要能用给定参数构造实例（默认实现会退回自带默认值，不会炸）。 */
    @Test
    void everyStrategyCanBeBuiltWithGivenTradeParams() {
        var trade = StrategyParams.momentum().trade().withHoldCap(2);
        var timing = StrategyParams.momentum().timing();
        for (var id : new String[]{"momentum", "value", "garp", "aigu", "aigu-base",
                "aigu-nhb", "pullback"}) {
            var params = StrategyParams.defaultsFor(id);
            var plugin = pluginFor(id);
            assertNotNull(plugin.createStrategy(params.trade().withHoldCap(2), params.timing()),
                "策略 " + id + " 用覆盖参数构造失败");
        }
        assertNotNull(trade);
        assertNotNull(timing);
    }

    private static StrategyPlugin pluginFor(String id) {
        return switch (id) {
            case "momentum" -> new com.jujin.agent.quant.strategy.MomentumPlugin();
            case "value" -> new com.jujin.agent.quant.strategy.ValuePlugin(null);
            case "garp" -> new com.jujin.agent.quant.strategy.GarpPlugin();
            case "aigu" -> new com.jujin.agent.quant.strategy.AiguPlugin();
            case "aigu-base" -> new com.jujin.agent.quant.strategy.AiguBasePlugin();
            case "aigu-nhb" -> new com.jujin.agent.quant.strategy.AiguNhbPlugin();
            case "pullback" -> new com.jujin.agent.quant.strategy.PullbackPlugin();
            default -> throw new IllegalArgumentException(id);
        };
    }
}
