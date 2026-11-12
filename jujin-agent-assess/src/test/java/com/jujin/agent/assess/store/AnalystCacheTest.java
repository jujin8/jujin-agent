package com.jujin.agent.assess.store;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 缓存键必须包含**模型** —— 依据是 2026-11-11 的一次真实事故：
 * 用故障桩做的注入测试把当日分析师缓存写脏（缓存键只有 code+role+date+style），
 * 真实模型跑同一只票直接命中，把桩文本当成分析结果，全程不报错。
 *
 * <p>这条测试钉住：换模型 → 不命中；同模型 → 命中。
 */
class AnalystCacheTest {

    private static final String CODE = "CACHEPROBE" + System.nanoTime();
    private static final LocalDate DAY = LocalDate.of(2026, 11, 11);

    @Test
    void differentModelsDoNotShareCache() {
        AnalystCache.save("local", CODE, Market.CN, "role_market", DAY,
            "真实模型给的结论", "bullish", 72, "value", "model-a");

        var same = AnalystCache.load("local", CODE, Market.CN, "role_market", DAY, "value", "model-a");
        assertNotNull(same, "同模型必须命中");
        assertEquals("真实模型给的结论", same.summary());

        assertNull(AnalystCache.load("local", CODE, Market.CN, "role_market", DAY, "value", "model-b"),
            "换模型不能命中旧缓存");
        assertNull(AnalystCache.load("local", CODE, Market.CN, "role_market", DAY, "value", ""),
            "未声明模型（测试替身/桩）与具名模型互不命中");
    }

    /** 空模型统一落成 unknown 段，文件名可读、不出现空段。 */
    @Test
    void blankModelGetsStableSegment() {
        AnalystCache.save("local", CODE, Market.CN, "role_news", DAY, "桩内容", "neutral", 50, "value", "");
        assertNotNull(AnalystCache.load("local", CODE, Market.CN, "role_news", DAY, "value", ""));
        assertNull(AnalystCache.load("local", CODE, Market.CN, "role_news", DAY, "value", "deepseek-v4-flash"));
    }
    /** 账户记忆/心法会进分析师 prompt —— 不同账户绝不能复用同一份缓存。 */
    @Test
    void differentAccountsDoNotShareCache() {
        AnalystCache.save("alice", CODE, Market.CN, "role_market", DAY,
            "alice 的结论", "bullish", 70, "value", "model-a");
        assertNotNull(AnalystCache.load("alice", CODE, Market.CN, "role_market", DAY, "value", "model-a"));
        assertNull(AnalystCache.load("bob", CODE, Market.CN, "role_market", DAY, "value", "model-a"));
    }

}
