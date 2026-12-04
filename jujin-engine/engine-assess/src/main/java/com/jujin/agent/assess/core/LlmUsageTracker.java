package com.jujin.agent.assess.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import com.jujin.agent.storage.port.Snapshot;

/**
 * LLM 用量与缓存计量 —— **进程级**。
 *
 * <p><b>为什么必须有</b>：在它之前，jujin 完全不知道一次诊断花了多少 token、
 * 前缀缓存命中了没有。没有度量，"优化"就是猜 —— 而猜错的代价是
 * "账单/延迟悄悄变差，没人会查"。
 *
 * <p><b>为什么记 {@code firstTokenMs}</b>：对本地单用户 agent，**省时间比省钱重要一个量级**。
 * 缓存命中真正带来的是"前缀不用重新预填充 → 首 token 更快"，
 * 而 jujin 的痛点恰恰是延迟（诊断 2–5 分钟、回测 5 分钟）。
 * 只记 token 不记首 token 时间，等于只看见账看不见体验。
 *
 * <p><b>为什么是静态</b>：这是"这个进程花了多少"的计数器，与任何实例状态无关。
 * 让每个 {@code LlmClient} 各持一份反而会分裂口径 —— fast/deep/thinking 三个客户端
 * 各有实例，用户要看的是总数。
 */
public final class LlmUsageTracker {

    /** 累计快照。 */
    public record Snapshot(long requests, long promptTokens, long completionTokens,
                           long cacheCreationTokens, long cacheHitTokens, long cacheMissTokens,
                           long serverToolCalls,
                           long firstTokenSamples, long firstTokenMsTotal,
                           long firstTokenMsMax, Map<String, Long> byModel,
                           Map<String, RoleUsage> byRole) {

        /** 缓存命中率（按 token 加权）；无数据时 -1。 */
        public double cacheHitRate() {
            long total = cacheHitTokens + cacheMissTokens;
            return total <= 0 ? -1 : (double) cacheHitTokens / total;
        }

        /** 平均首 token 延迟；无样本时 -1。 */
        public double avgFirstTokenMs() {
            return firstTokenSamples <= 0 ? -1 : (double) firstTokenMsTotal / firstTokenSamples;
        }
    }

    private static final AtomicLong REQUESTS = new AtomicLong();
    private static final AtomicLong PROMPT = new AtomicLong();
    private static final AtomicLong COMPLETION = new AtomicLong();
    private static final AtomicLong CACHE_CREATION = new AtomicLong();
    private static final AtomicLong HIT = new AtomicLong();
    private static final AtomicLong SERVER_TOOL_CALLS = new AtomicLong();
    private static final AtomicLong MISS = new AtomicLong();
    private static final AtomicLong FT_SAMPLES = new AtomicLong();
    private static final AtomicLong FT_TOTAL = new AtomicLong();
    private static final AtomicLong FT_MAX = new AtomicLong();
    private static final Map<String, Long> BY_MODEL = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 当前执行中的**节点角色**（由 {@code TaskGraphDriver} 在节点边界设置）。
     *
     * <p>用 ThreadLocal 而不是给 {@code LlmClient} 加参数：调用点有十几处
     * （分析师/辩论/计划/PM 各自直接调 client），逐个传参会漏、会漂。
     * 在**节点边界**设一次即可覆盖全部 —— DAG 节点 id 天然就是角色名。
     *
     * <p>并行节点各跑在自己的线程上，ThreadLocal 不会串。
     */
    private static final ThreadLocal<String> ROLE = new ThreadLocal<>();

    /** 每个角色的累计（token、命中、首 token）。 */
    public record RoleUsage(long requests, long promptTokens, long cacheHit, long cacheMiss,
                            long firstTokenSamples, long firstTokenMsTotal) {}

    private static final Map<String, RoleUsage> BY_ROLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 进入某个节点的执行（幂等覆盖；嵌套时以最内层为准）。 */
    public static void enterRole(String role) {
        ROLE.set(role == null || role.isBlank() ? "unknown" : role);
    }

    /** 离开节点。 */
    public static void exitRole() {
        ROLE.remove();
    }

    private LlmUsageTracker() {}

    /**
     * 记一次调用。
     *
     * @param cacheHit  命中前缀的 token（provider 不报则传 0）
     * @param cacheMiss 未命中的 token（provider 不报则把 promptTokens 当 miss）
     * @param firstTokenMs 首 token 延迟（非流式传 -1 表示无样本）
     */
    public static void record(String model, long promptTokens, long completionTokens,
                              long cacheHit, long cacheMiss, long firstTokenMs) {
        record(model, promptTokens, completionTokens, 0, cacheHit, cacheMiss, 0, firstTokenMs);
    }

    /** 带 cache creation 与 server tool 计数的完整入口。 */
    public static void record(String model, long promptTokens, long completionTokens,
                              long cacheCreation, long cacheHit, long cacheMiss,
                              long serverToolCalls, long firstTokenMs) {
        REQUESTS.incrementAndGet();
        if (promptTokens > 0) PROMPT.addAndGet(promptTokens);
        if (completionTokens > 0) COMPLETION.addAndGet(completionTokens);
        if (cacheCreation > 0) CACHE_CREATION.addAndGet(cacheCreation);
        if (cacheHit > 0) HIT.addAndGet(cacheHit);
        if (serverToolCalls > 0) SERVER_TOOL_CALLS.addAndGet(serverToolCalls);
        if (cacheMiss > 0) MISS.addAndGet(cacheMiss);
        if (firstTokenMs >= 0) {
            FT_SAMPLES.incrementAndGet();
            FT_TOTAL.addAndGet(firstTokenMs);
            FT_MAX.accumulateAndGet(firstTokenMs, Math::max);
        }
        if (model != null && !model.isBlank()) {
            BY_MODEL.merge(model, 1L, Long::sum);
        }
        String role = ROLE.get();
        if (role != null) {
            BY_ROLE.merge(role, new RoleUsage(1, Math.max(0, promptTokens),
                    Math.max(0, cacheHit), Math.max(0, cacheMiss),
                    firstTokenMs >= 0 ? 1 : 0, Math.max(0, firstTokenMs)),
                (a, b) -> new RoleUsage(a.requests() + b.requests(),
                    a.promptTokens() + b.promptTokens(),
                    a.cacheHit() + b.cacheHit(), a.cacheMiss() + b.cacheMiss(),
                    a.firstTokenSamples() + b.firstTokenSamples(),
                    a.firstTokenMsTotal() + b.firstTokenMsTotal()));
        }
    }

    public static Snapshot snapshot() {
        var byModel = new LinkedHashMap<String, Long>();
        BY_MODEL.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByKey())
            .forEach(e -> byModel.put(e.getKey(), e.getValue()));
        var byRole = new java.util.TreeMap<String, RoleUsage>();
        byRole.putAll(BY_ROLE);
        return new Snapshot(REQUESTS.get(), PROMPT.get(), COMPLETION.get(),
            CACHE_CREATION.get(), HIT.get(), MISS.get(), SERVER_TOOL_CALLS.get(),
            FT_SAMPLES.get(), FT_TOTAL.get(), FT_MAX.get(),
            Map.copyOf(byModel), Map.copyOf(byRole));
    }

    /** 测试/重置用。 */
    public static void reset() {
        REQUESTS.set(0); PROMPT.set(0); COMPLETION.set(0);
        CACHE_CREATION.set(0); HIT.set(0); MISS.set(0); SERVER_TOOL_CALLS.set(0);
        FT_SAMPLES.set(0); FT_TOTAL.set(0); FT_MAX.set(0);
        BY_MODEL.clear();
        BY_ROLE.clear();
        ROLE.remove();
    }

    /**
     * 从 provider 的 {@code usage} 对象里取数与记录 —— **兼容两种命名**。
     *
     * <p>DeepSeek/OpenAI 兼容侧：{@code prompt_cache_hit_tokens} / {@code prompt_cache_miss_tokens}；
     * Anthropic 侧：{@code cache_read_input_tokens}。
     * 取不到就按"全 miss"计 —— 宁可低估命中率，也不要虚报。
     */
    public static void recordFromUsage(String model, com.jujin.freeway.commons.json.JsonObject usage,
                                       long firstTokenMs) {
        if (usage == null) {
            record(model, 0, 0, 0, 0, firstTokenMs);
            return;
        }
        long prompt = num(usage, "prompt_tokens", num(usage, "input_tokens", 0));
        long completion = num(usage, "completion_tokens", num(usage, "output_tokens", 0));
        long creation = num(usage, "cache_creation_input_tokens",
            num(usage, "cache_creation_tokens", 0));
        long hit = num(usage, "prompt_cache_hit_tokens", num(usage, "cache_read_input_tokens", 0));
        long miss = num(usage, "prompt_cache_miss_tokens", 0);
        if (miss <= 0 && prompt > 0) miss = Math.max(0, prompt - hit);
        long toolCalls = 0;
        var toolUsage = usage.getObject("server_tool_use");
        if (toolUsage != null) {
            toolCalls = num(toolUsage, "web_search_requests", 0)
                + num(toolUsage, "tool_search", 0);
        }
        record(model, prompt, completion, creation, hit, miss, toolCalls, firstTokenMs);
    }

    private static long num(com.jujin.freeway.commons.json.JsonObject o, String key, long dflt) {
        try {
            Long v = o.getLong(key);
            return v == null ? dflt : v;
        } catch (RuntimeException e) {
            return dflt;
        }
    }
}
