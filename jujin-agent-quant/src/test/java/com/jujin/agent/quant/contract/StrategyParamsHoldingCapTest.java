package com.jujin.agent.quant.contract;

import com.jujin.agent.quant.contract.StrategyParams.TimingPolicy;
import com.jujin.agent.quant.contract.StrategyParams.TradeParams;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `TradeParams.withHoldingCap` —— 回测接口 `?topN=` 的落点。
 *
 * <p>它复制一整个 record（40+ 字段），**错一位就是静默的语义漂移**（止损变止盈这种事不报错）。
 * 所以逐字段反射比对，并且对**四个真实预设**都跑一遍：只测 momentum 会漏掉那些
 * "Builder 默认值恰好等于该预设取值"的字段（漏拷也照样通过）。
 */
class StrategyParamsHoldingCapTest {

    private static final String[] PRESETS = {"momentum", "value", "garp", "aigu"};

    /** 只有 holdCount 变，其余字段逐位相同 —— 四个预设各验一遍。 */
    @Test
    void onlyHoldCountChanges() throws Exception {
        for (String id : PRESETS) {
            var base = StrategyParams.defaultsFor(id).trade();
            var capped = base.withHoldingCap(3);

            for (var c : TradeParams.class.getRecordComponents()) {
                if (c.getName().equals("holdCount")) continue;
                assertEquals(c.getAccessor().invoke(base), c.getAccessor().invoke(capped),
                    id + "." + c.getName() + " 不该被 withHoldingCap 改动");
            }
            assertEquals(3, capped.holdCount(), id + " 的持仓上限应收到 3");
        }
    }

    /** 传得比默认更宽 → 不放开（择时 targetCount 才是真上限，这里只是不收紧）。 */
    @Test
    void largerCapIsANoOp() {
        for (String id : PRESETS) {
            var base = StrategyParams.defaultsFor(id).trade();
            assertEquals(base.holdCount(), base.withHoldingCap(999).holdCount(), id);
        }
    }

    /**
     * **每个字段都设成非默认值**再 cap：漏拷字段、"Builder 默认值恰好等于该预设取值"
     * 这类漏网全都会现形。对新增字段天然敏感，不用维护预设列表。
     */
    @Test
    void everyFieldSetToNonDefaultSurvivesTheCap() throws Exception {
        var all = TradeParams.builder("test")
            .holdCount(9).singleMaxPct(11).cashBufferPct(12).confirmDays(13)
            .stopLoss(0.14).takeProfit(0.15).signalFloor(0.16).rankFloor(17).scoreFloor(0.18)
            .addScoreMin(0.19).entryGateValue(20, 21).entryGate(0.22)
            .minHoldingDays(23).maxHoldingDays(24).reviewInterval(25).replaceDelta(0.26)
            .tieredProfit(0.27, 0.28, 0.29, 0.30)
            .trailingStop(0.31, 0.32).hardStop(true)
            .kellyFilter(0.33).sectorBoost(-0.34, 0.35).weakCutCount(36)
            .chopGateBoost(0.37).bearGateBoost(0.38).bearStopLoss(0.39)
            .overheatGate(0.40, 0.41).weakGate(0.42, 0.43)
            .weakClear(0.44).weakClearWidth(0.45)
            .maVeto(true).chaseFilter(0.46)
            .build();
        var capped = all.withHoldingCap(2);

        for (var c : TradeParams.class.getRecordComponents()) {
            if (c.getName().equals("holdCount")) continue;
            assertEquals(c.getAccessor().invoke(all), c.getAccessor().invoke(capped),
                "字段 " + c.getName() + " 在 withHoldingCap 里漏拷或写错");
        }
        assertEquals(2, capped.holdCount());
    }

    /** cap ≤ 0 表示"不覆盖"，必须原样返回（而不是把 holdCount 压成 0 = 永不建仓）。 */
    @Test
    void nonPositiveCapLeavesParamsUntouched() {
        var base = StrategyParams.value().trade();
        assertSame(base, base.withHoldingCap(0));
        assertSame(base, base.withHoldingCap(-5));
    }

    /**
     * 每个注册策略都必须**自己实现**带参构造，否则"传了不上报"会静默无效果。
     *
     * <p>只断言"能构造出非 null 实例"是没用的：接口默认实现会退回无参构造，
     * 恰好让漏实现的插件通过这条检查 —— 而它正是唯一会失效的那一类。
     */
    @Test
    void everyPluginOverridesTheParameterisedFactory() throws Exception {
        var sig = StrategyPlugin.class.getMethod("createStrategy", TradeParams.class, TimingPolicy.class);
        for (String id : new String[]{"momentum", "value", "garp", "aigu", "aigu-base",
                "aigu-nhb", "pullback"}) {
            var plugin = pluginFor(id);
            assertNotEquals(StrategyPlugin.class,
                plugin.getClass().getMethod("createStrategy", TradeParams.class, TimingPolicy.class)
                    .getDeclaringClass(),
                id + " 没覆写 createStrategy(trade, timing)，传参对它无效");
            var params = StrategyParams.defaultsFor(StrategyPlugin.canonicalId(id));
            assertNotNull(plugin.createStrategy(params.trade().withHoldingCap(2), params.timing()),
                id + " 用覆盖参数构造失败");
        }
        assertNotNull(sig);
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
