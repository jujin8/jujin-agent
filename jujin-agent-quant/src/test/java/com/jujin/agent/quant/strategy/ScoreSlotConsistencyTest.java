package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.StockScore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * 策略 id → 评分槽位 的一致性。
 *
 * <p>为什么需要这道断言：槽位有**两个声明点** —— 插件覆写的 {@code slot()}，以及
 * {@code ScoreSlot.ofId} 按 id 反推的那张表（{@code StockScore.compositeFor(String)}
 * 拿不到插件实例，只能查表）。两处一旦漂移，排序口径就会静默变错，而返回值看起来
 * 完全正常：{@code pullback} 曾经就是这么被按 valueScore 排序的。
 *
 * <p>所以这里遍历**全部内置插件**逐个比对。新增策略时如果忘了登记 ofId，这个测试会红。
 */
class ScoreSlotConsistencyTest {

    /** 与 AnalysisModule 的插件注册清单一一对应（价值策略需要依赖，slot() 用不到，传 null）。 */
    private static List<StrategyPlugin> builtins() {
        return List.of(
            new MomentumPlugin(),
            new ValuePlugin(null),
            new GarpPlugin(),
            new AiguPlugin(),
            new AiguBasePlugin(),
            new AiguNhbPlugin(),
            new PullbackPlugin());
    }

    @Test
    void everyPluginSlotMatchesIdMapping() {
        for (var p : builtins()) {
            assertEquals(Optional.of(p.slot()), ScoreSlot.ofId(p.id()),
                "ScoreSlot.ofId 与插件 " + p.id() + " 声明的 slot() 不一致");
        }
    }

    @Test
    void aliasesResolveToTheSameSlotAsCanonicalId() {
        assertEquals(ScoreSlot.MOMENTUM, ScoreSlot.ofId("trend").orElseThrow());
        assertEquals(ScoreSlot.MOMENTUM, ScoreSlot.ofId("mom").orElseThrow());
        assertEquals(ScoreSlot.GARP, ScoreSlot.ofId("growth").orElseThrow());
        assertEquals(ScoreSlot.VALUE, ScoreSlot.ofId("valuecontrarian").orElseThrow());
        assertEquals(ScoreSlot.AIGU, ScoreSlot.ofId("PULLBACK").orElseThrow(), "大小写不敏感");
    }

    @Test
    void unknownIdIsEmpty() {
        assertTrue(ScoreSlot.ofId("no-such-strategy").isEmpty());
        assertTrue(ScoreSlot.ofId(null).isEmpty());
        assertTrue(ScoreSlot.ofId("  ").isEmpty());
    }

    /** 三个变体必须排在自己的 aigu 分上，而不是 default 分支的 valueScore。 */
    @Test
    void variantsRankByAiguScore() {
        var s = score(/* value */ 10, /* momentum */ 20, /* garp */ 30, /* aigu */ 40);

        assertEquals(40, s.compositeFor("aigu"));
        assertEquals(40, s.compositeFor("aigu-base"));
        assertEquals(40, s.compositeFor("aigu-nhb"));
        assertEquals(40, s.compositeFor("pullback"));
    }

    @Test
    void fourClassicStrategiesKeepTheirOwnScore() {
        var s = score(10, 20, 30, 40);

        assertEquals(10, s.compositeFor("value"));
        assertEquals(20, s.compositeFor("momentum"));
        assertEquals(30, s.compositeFor("garp"));
    }

    /** 未知 id 与 null 仍退回 valueScore —— 保持旧行为，不引入新的静默改变。 */
    @Test
    void unknownIdFallsBackToValueScore() {
        var s = score(10, 20, 30, 40);

        assertEquals(10, s.compositeFor("whatever"));
        assertEquals(10, s.compositeFor((String) null));
    }

    private static StockScore score(double value, double momentum, double garp, double aigu) {
        return new StockScore("600519", "贵州茅台", "白酒",
            /* tech */ 50, /* fundamental */ 50, /* sentiment */ 50, /* flow */ 50,
            value, momentum, garp, aigu,
            /* valuation */ 50, /* roadmap */ 50, /* bearStrike */ 50,
            /* counterStrike */ 50, /* consolZone */ 50);
    }
}
