package com.jujin.agent.abilities.support.ledger;

import com.jujin.agent.storage.db.AttributionStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 情境分桶的**口径**（SQL 表达式）。
 *
 * <p>为什么测它：分桶决定了"它在什么情况下不准"这句话是否可信。
 * 阈值写错不会报错，只会给出一个看着合理、其实分错组的结论。
 */
class ContextBucketTest {

    @Test
    void positionBuckets() {
        String e = AttributionStore.bucketExpr("pos");
        assertTrue(e.contains(">= 70"), e);
        assertTrue(e.contains("<= 30"), e);
        assertTrue(e.contains("'high'") && e.contains("'low'") && e.contains("'mid'"), e);
        // 空值不能落进 mid（否则"没数据"会被当成"中位"，把样本悄悄污染）
        assertTrue(e.contains("'na'"), e);
    }

    @Test
    void trendBucketsUseFivePercent() {
        String e = AttributionStore.bucketExpr("trend");
        assertTrue(e.contains("0.05") && e.contains("-0.05"), e);
        assertTrue(e.contains("'up'") && e.contains("'down'") && e.contains("'flat'"), e);
    }

    @Test
    void volAndMarketSlicesExist() {
        assertTrue(AttributionStore.bucketExpr("vol").contains("'high'"));
        String m = AttributionStore.bucketExpr("mkt");
        assertTrue(m.contains("'bull'") && m.contains("'bear'") && m.contains("'range'"), m);
    }

    /** 未知/缺省 slice 不加后缀（返回空字符串），避免角色名被拼成奇怪的形状。 */
    @Test
    void unknownSliceIsEmpty() {
        assertEquals("''", AttributionStore.bucketExpr(null));
        assertEquals("''", AttributionStore.bucketExpr("none"));
        assertEquals("''", AttributionStore.bucketExpr("whatever"));
    }
}
