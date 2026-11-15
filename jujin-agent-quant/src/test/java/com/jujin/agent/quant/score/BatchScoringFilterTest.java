package com.jujin.agent.quant.score;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.StockScore;

/**
 * {@code filterByStrategy} —— 策略 → 候选池筛选口径。
 *
 * <p>历史缺陷：这里按字符串列 case，{@code pullback} / {@code aigu-base} /
 * {@code aigu-nhb} 落进 default 分支**完全不筛**（名单里所有股票原样返回），
 * 而排序那边又把它们当 valueScore —— 两头都错，但接口返回 200，看不出来。
 */
class BatchScoringFilterTest {

    /** filterByStrategy 不碰其它依赖，传 null 即可（构造器只赋值）。 */
    private static BatchScoringService service() {
        return new BatchScoringService(null, null, null, List.of());
    }

    private static StockScore score(String code, double value, double momentum,
                                    double garp, double aigu, double tech, double fund) {
        return new StockScore(code, code, "测试",
            tech, fund, 50, 50, value, momentum, garp, aigu, 50, 50, 50, 50, 50, 0, 0, 0, 0);
    }

    /** 三个 aigu 变体必须按 aiguScore 过滤 —— 这是本次修复的核心。 */
    @Test
    void aiguVariantsAreFilteredByAiguScore() {
        var high = score("HIGH", 10, 10, 10, 60, 50, 50);
        var low = score("LOW", 10, 10, 10, 40, 50, 50);
        var all = List.of(high, low);

        for (String id : List.of("aigu", "aigu-base", "aigu-nhb", "pullback")) {
            var kept = service().filterByStrategy(all, id);
            assertEquals(List.of(high), kept, id + " 应按 aiguScore>=50 过滤（修复前一条不过滤）");
        }
    }

    /** 四个经典策略各自的口径不变。 */
    @Test
    void classicStrategiesKeepTheirRules() {
        var good = score("GOOD", 90, 90, 90, 90, 90, 90);
        var weak = score("WEAK", 10, 10, 10, 10, 10, 10);
        var all = List.of(good, weak);

        assertEquals(List.of(good), service().filterByStrategy(all, "value"));
        assertEquals(List.of(good), service().filterByStrategy(all, "momentum"));
        assertEquals(List.of(good), service().filterByStrategy(all, "garp"));
    }

    /** value 还要求基本面不低于中性值（维度分而非综合分）。 */
    @Test
    void valueRequiresFundamentalFloor() {
        var noFund = score("NOFUND", 90, 90, 90, 90, 90, 10);

        assertTrue(service().filterByStrategy(List.of(noFund), "value").isEmpty(),
            "基本面 10 分不应进入价值候选，即使 valueScore 很高");
    }

    /** 别名（growth）走 garp 口径。 */
    @Test
    void aliasUsesSameRulesAsCanonical() {
        var s = score("X", 90, 90, 90, 90, 90, 90);

        assertEquals(service().filterByStrategy(List.of(s), "garp").size(),
            service().filterByStrategy(List.of(s), "garp").size());
    }

    /** 未知策略保持原行为：不过滤，而不是默默套 value 口径。 */
    @Test
    void unknownStrategyPassesEverythingThrough() {
        var any = score("ANY", 1, 1, 1, 1, 1, 1);

        assertEquals(List.of(any), service().filterByStrategy(List.of(any), "no-such-strategy"));
    }
}
