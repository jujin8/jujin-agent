package com.jujin.agent.assess;

import com.jujin.agent.assess.core.LlmUsageTracker;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计量 —— 错了不会报错，只会让"缓存有没有生效"变成一笔糊涂账。
 */
class LlmUsageTrackerTest {

    @BeforeEach
    void clean() {
        LlmUsageTracker.reset();
    }

    @Test
    void accumulatesAcrossCalls() {
        LlmUsageTracker.record("fast", 1000, 200, 800, 200, 120);
        LlmUsageTracker.record("fast", 500, 100, 400, 100, 80);

        var s = LlmUsageTracker.snapshot();
        assertEquals(2, s.requests());
        assertEquals(1500, s.promptTokens());
        assertEquals(300, s.completionTokens());
        assertEquals(1200, s.cacheHitTokens());
        assertEquals(300, s.cacheMissTokens());
        assertEquals(0.8, s.cacheHitRate(), 1e-9);
        assertEquals(100, s.avgFirstTokenMs(), 1e-9);
        assertEquals(120, s.firstTokenMsMax());
        assertEquals(2L, s.byModel().get("fast"));
    }

    /** 无数据时是 -1，不是 0 —— 0 会被读成"一次都没命中"。 */
    @Test
    void noDataIsMinusOneNotZero() {
        var s = LlmUsageTracker.snapshot();
        assertEquals(-1, s.cacheHitRate(), 1e-9);
        assertEquals(-1, s.avgFirstTokenMs(), 1e-9);
        assertEquals(0, s.requests());
    }

    /** 非流式没有首 token 概念：传 -1 不应污染平均值。 */
    @Test
    void nonStreamingDoesNotPolluteFirstTokenAverage() {
        LlmUsageTracker.record("fast", 100, 10, 0, 100, -1);
        LlmUsageTracker.record("fast", 100, 10, 50, 50, 200);

        var s = LlmUsageTracker.snapshot();
        assertEquals(1, s.firstTokenSamples(), "只有流式那次算样本");
        assertEquals(200, s.avgFirstTokenMs(), 1e-9);
    }

    /** DeepSeek 口径：显式 hit/miss 两个字段。 */
    @Test
    void parsesDeepSeekUsage() {
        var usage = JsonUtils.parseObject(
            "{\"prompt_tokens\":2000,\"completion_tokens\":300,"
            + "\"prompt_cache_hit_tokens\":1800,\"prompt_cache_miss_tokens\":200}");
        LlmUsageTracker.recordFromUsage("deep", usage, 150);

        var s = LlmUsageTracker.snapshot();
        assertEquals(2000, s.promptTokens());
        assertEquals(1800, s.cacheHitTokens());
        assertEquals(200, s.cacheMissTokens());
        assertEquals(0.9, s.cacheHitRate(), 1e-9);
    }

    /** Anthropic 口径：cache_read_input_tokens。 */
    @Test
    void parsesAnthropicStyleUsage() {
        var usage = JsonUtils.parseObject(
            "{\"input_tokens\":1000,\"output_tokens\":50,\"cache_read_input_tokens\":700}");
        LlmUsageTracker.recordFromUsage("claude", usage, 90);

        var s = LlmUsageTracker.snapshot();
        assertEquals(1000, s.promptTokens());
        assertEquals(700, s.cacheHitTokens());
        assertEquals(300, s.cacheMissTokens(), "miss 由 prompt-hit 推出来");
    }

    @Test
    void parsesCacheCreationAndServerToolUsage() {
        var usage = JsonUtils.parseObject(
            "{\"input_tokens\":1000,\"output_tokens\":50,"
            + "\"cache_creation_input_tokens\":300,"
            + "\"cache_read_input_tokens\":400,"
            + "\"server_tool_use\":{\"web_search_requests\":2,\"tool_search\":1}}");
        LlmUsageTracker.recordFromUsage("claude", usage, 90);

        var s = LlmUsageTracker.snapshot();
        assertEquals(300, s.cacheCreationTokens());
        assertEquals(3, s.serverToolCalls());
    }

    /** 只报 prompt_tokens、不报缓存字段 → 按全 miss 计（宁可低估，不虚报）。 */
    @Test
    void missingCacheFieldsCountAsMiss() {
        var usage = JsonUtils.parseObject("{\"prompt_tokens\":800,\"completion_tokens\":20}");
        LlmUsageTracker.recordFromUsage("x", usage, 10);

        var s = LlmUsageTracker.snapshot();
        assertEquals(0, s.cacheHitTokens());
        assertEquals(800, s.cacheMissTokens());
        assertEquals(0.0, s.cacheHitRate(), 1e-9);
    }

    @Test
    void nullUsageStillCountsRequest() {
        LlmUsageTracker.recordFromUsage("x", null, -1);
        assertEquals(1, LlmUsageTracker.snapshot().requests());
    }
}
