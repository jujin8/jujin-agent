package com.jujin.agent.llm;

import com.jujin.freeway.commons.json.JsonArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * LLM 调用的重试策略 —— 哪些失败该重试、等多久、截断时怎么抬预算。
 *
 * <p>从 {@link LlmClientDefault} 抽出。抽出的理由不是行数，而是可测性：
 * 重试的每条规则（空正文、finish=length 抬预算、400 退回原预算、不可重试的 4xx、
 * 取消不算网络故障）都各有踩坑记录，集中在一个类里才容易逐条对照测试。
 * 这里不建立连接、不解析响应，只通过 {@link Attempt} 调一次「发送」。
 */
final class LlmRetryPolicy {

    private static final Logger LOG = LoggerFactory.getLogger(LlmRetryPolicy.class);

    private LlmRetryPolicy() {}

    /** 一次发送尝试 —— 已包含并发槽位与主/备网关故障转移。 */
    @FunctionalInterface
    interface Attempt {
        LlmRawMessage send(String body) throws IOException, InterruptedException;
    }

    /**
     * 调用一次并取回 content，空内容（推理模型偶发 finish=stop 但无正文）时
     * 带退避重试最多 3 次。仅重试"空内容"——真实 API 错误（401/400/429/5xx）
     * 直接抛出。
     *
     * <p><b>截断感知重试</b>：空正文伴随 {@code finish_reason=length}（推理把 token
     * 预算吃满）时，重发请求把 {@code max_tokens} 翻倍，而不是原样重放——原样重放
     * 每次都只是再赌一次"这轮推理短一点"，实测 600519 的 PM 终判连赌 3 轮、
     * 单节点耗时 292s（2026-10-13）。抬升后的请求若不被网关接受（如 400），
     * 自动退回原始预算再试，不劣于旧行为。
     */
    static String contentAttempts(String body, int maxTokens, int maxBudgetTokens,
                                  LlmRequestBuilder requests, Attempt attempt)
            throws IOException, InterruptedException {
        IOException last = null;
        int budget = maxTokens;
        String current = body;
        boolean escalated = false;
        for (int round = 1; round <= 3; round++) {
            try {
                var resp = attempt.send(current);
                String content = resp.getString("content");
                String finish = resp.finishReason();
                if ("length".equals(finish)) {
                    // **截断**：模型把正文截在字符串中段。以前这里只在"正文为空"时才抬预算，
                    // 于是"半截 JSON"（更常见的形态）直接落到解析失败、且**不重试** ——
                    // 用截断桩实跑（2026-11-11）看到的正是：一次调用、一个维度没了，
                    // 而抬预算这套机制本来就是为它准备的。
                    if (round < 3 && budget < maxBudgetTokens) {
                        budget = Math.min(budget * 2, maxBudgetTokens);
                        current = requests.withMaxTokens(body, budget);
                        escalated = true;
                        LOG.warn("LLM truncated (finish=length{}) — retrying with max_tokens={} (attempt {}/3)",
                            content == null || content.isBlank() ? ", empty" : ", partial",
                            budget, round);
                        continue;
                    }
                    // 预算到顶仍截断：如实抛，让上层按"截断"而不是"格式坏了"记录
                    throw new IOException("LLM output truncated (finish=length, max_tokens="
                        + budget + ")");
                }
                if (content == null || content.isBlank()) {
                    throw new IOException("LLM returned empty content (finish="
                        + (finish != null ? finish : "?") + ")");
                }
                return content;
            } catch (IOException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "";
                if (e instanceof LlmApiException api && !api.retryable()) {
                    // 抬预算后的请求被网关以 400 拒绝：退回原预算再试，别直接硬失败。
                    if (escalated && current != body && round < 3) {
                        LOG.warn("escalated request rejected ({}), falling back to max_tokens={}",
                            msg, maxTokens);
                        current = body;
                        escalated = false;
                        budget = maxTokens;
                        continue;
                    }
                    throw e;
                }
                if (e instanceof LlmApiException api && api.retryable() && round < 3) {
                    long waitMs = api.retryAfterMs() != null ? api.retryAfterMs() : 1000L * round;
                    LOG.warn("LLM {} (HTTP {}) attempt {}/3 — retrying in {}ms",
                        api.kind(), api.status(), round, waitMs);
                    Thread.sleep(waitMs);
                    continue;
                }
                if (!msg.contains("empty content")) {
                    // 抬升预算后的请求可能不被网关接受（max_tokens 超上限 → 400）：
                    // 退回原始预算再试一次，别把"本可成功的调用"变成硬失败。
                    if (escalated && round < 3) {
                        LOG.warn("escalated request rejected ({}), falling back to max_tokens={}",
                            msg, maxTokens);
                        current = body;
                        escalated = false;
                        budget = maxTokens;
                        continue;
                    }
                    throw e;
                }
                last = e;
                if (round < 3) {
                    if (msg.contains("finish=length") && budget < maxBudgetTokens) {
                        budget = Math.min(budget * 2, maxBudgetTokens);
                        current = requests.withMaxTokens(body, budget);
                        escalated = true;
                        LOG.warn("LLM truncated (finish=length, empty content) — "
                            + "retrying with max_tokens={} (attempt {}/3)", budget, round);
                    } else {
                        LOG.warn("LLM empty content (attempt {}/3), retrying in {}ms",
                            round, 1500L * round);
                        Thread.sleep(1500L * round);
                    }
                }
            }
        }
        throw last;
    }

    /**
     * Agent 回合使用的非流式重试：空正文和可重试 HTTP/传输错误最多重试 3 次。
     *
     * <p>与结构化调用（{@code contentAttempts}）保持同一原则，但保留
     * 最后一次响应的 finish_reason/usage，供 {@link LlmTurnResult} 精确映射。
     * 一旦拿到正文或工具调用就返回；已开始向调用方吐内容的重试不在这里发生。
     */
    static LlmRawMessage turnAttempts(Attempt attempt, String body)
            throws IOException, InterruptedException {
        IOException last = null;
        for (int round = 1; round <= 3; round++) {
            try {
                var message = attempt.send(body);
                if (usableTurn(message)) return message;
                last = new IOException("LLM returned empty content (finish="
                    + (message.finishReason() == null ? "?" : message.finishReason()) + ")");
            } catch (IOException e) {
                if (e instanceof LlmApiException api && !api.retryable()) throw e;
                last = e;
            }
            if (round < 3) {
                long waitMs = last instanceof LlmApiException api && api.retryAfterMs() != null
                    ? api.retryAfterMs() : 500L * round;
                LOG.warn("LLM turn retry (attempt {}/3) after {} — waiting {}ms",
                    round, last.getMessage(), waitMs);
                Thread.sleep(waitMs);
            }
        }
        if (last instanceof LlmApiException api) throw api;
        throw LlmApiException.protocol("LLM returned empty content after retries: "
            + (last == null ? "unknown" : last.getMessage()));
    }

    static boolean usableTurn(LlmRawMessage message) {
        if (message == null || message.raw() == null) return false;
        String content = message.raw().getString("content");
        if (content != null && !content.isBlank()) return true;
        // 不用 getArray：字段存在但类型不对时它会抛 IllegalArgumentException，
        // 让重试层误以为调用没返回。形状错误交给协议映射层报 PROTOCOL。
        Object rawCalls = message.raw().get("tool_calls");
        if (rawCalls == null) return false;
        if (rawCalls instanceof JsonArray calls) return !calls.isEmpty();
        return true;
    }

    /**
     * 这个异常是不是"线程被中断"（取消）。
     *
     * <p>JDK HttpClient 在读 body 时可能抛 {@link java.io.InterruptedIOException} /
     * {@link java.nio.channels.ClosedByInterruptException}，也可能只是留下中断位；
     * 只看 {@link InterruptedException} 会把它误判成可重试的网络故障。
     */
    static boolean isInterruption(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return true;
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            if (t instanceof InterruptedException
                    || t instanceof java.io.InterruptedIOException
                    || t instanceof java.nio.channels.ClosedByInterruptException) {
                return true;
            }
        }
        return false;
    }

    /** 连接级失败（区别于 API 返回非 200）— 这类失败重建 client 才有意义。 */
    static boolean isConnectionLevel(IOException e) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return m.contains("deadline exceeded") || m.contains("timed out")
            || m.contains("timeout") || m.contains("connection") || m.contains("reset")
            || m.contains("closed") || m.contains("i/o");
    }
}
