package com.jujin.agent.assess.analyst;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 哪些错误值得"等一下再试" —— 依据是故障桩的实跑（2026-11-11）。
 *
 * <p>实跑看到：429 的重试在 2.8 秒内就打出去了（全是请求本身耗时），对真正的限流毫无意义；
 * 超时那次重试又恰好赶在连接还坏着的时候。所以对明确的瞬时信号加一次短退避，
 * 其余错误保持原样 —— **不做无差别退避**，否则真 bug 会被拖慢掩盖。
 */
class TransientErrorTest {

    @Test
    void rateLimitAndServerErrorsAreTransient() {
        assertTrue(AnalystData.transientError("LLM API error 429: {\"error\":\"rate limit\"}"));
        assertTrue(AnalystData.transientError("LLM API error 503: service unavailable"));
        assertTrue(AnalystData.transientError("request timed out"));
        assertTrue(AnalystData.transientError(
            "LLM request deadline exceeded (150s) — stale connection?"));
        assertTrue(AnalystData.transientError("Connection reset by peer"));
        assertTrue(AnalystData.transientError(
            "LLM returned empty body (HTTP 200, 0 bytes) — 代理/网关截断或上游异常"));
    }

    /** 拒答、解析失败、401 这些不该退避：等多久都不会变，退避只会让诊断更慢。 */
    @Test
    void refusalsAndBadInputsAreNotTransient() {
        assertFalse(AnalystData.transientError(
            "模型拒答（供应商内容策略）：The request was rejected because it was considered high risk"));
        assertFalse(AnalystData.transientError("LLM API error 401: invalid api key"));
        assertFalse(AnalystData.transientError("parseJsonSafely both attempts failed"));
        assertFalse(AnalystData.transientError(null));
    }
}
