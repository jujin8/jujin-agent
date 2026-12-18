package com.jujin.agent.assess.analyst;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.runtime.identity.LlmAccountContext;
import com.jujin.agent.llm.ModelVersion;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.llm.LlmRefusalException;
import com.jujin.agent.assess.render.AnalystPrompts;
import com.jujin.agent.assess.store.AnalystCache;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 分析师执行运行时 —— 与分析师实现**组合**使用。
 *
 * <p>{@link AnalystSupport} 把分析师自己的 hooks 交给它；线程绑定上下文、输出状态、
 * LLM 预算/重试与模型指纹都随实例走，不靠继承获得。这样：
 * <ul>
 *   <li>并发诊断不会因为基类字段/Runtime 状态串扰；</li>
 *   <li>执行语义可以独立测试/替换，不必继承模板；</li>
 *   <li>分析师类只剩"这个角色做什么"的 hooks。</li>
 * </ul>
 */
final class AnalystRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystRuntime.class);
    private static final ExecutorService LLM_WORKER =
        Executors.newVirtualThreadPerTaskExecutor();

    record SessionCtx(DataSession session, TopicDataResolver store,
                      String investStyle, LocalDate asOf) { }

    static final class OutputState {
        String summary;
        String sentiment = "neutral";
        int confidence = 50;
    }

    private static final ThreadLocal<SessionCtx> SESSION_CTX = new ThreadLocal<>();
    private static final ThreadLocal<OutputState> OUTPUT_CTX = new ThreadLocal<>();
    private static final ThreadLocal<String> REFUSAL_CTX = new ThreadLocal<>();
    /** begin 打开、end 关闭的 LLM 账户作用域（本线程）。 */
    private static final ThreadLocal<LlmAccountContext.Scope> LLM_SCOPE = new ThreadLocal<>();

    record Budgeted(JsonObject value, boolean timedOut) {
        static Budgeted of(JsonObject v) { return new Budgeted(v, false); }
        static Budgeted timeout() { return new Budgeted(null, true); }
    }

    private final AnalystHooks owner;
    private final LlmClient llm;
    private final DiagnosisMemories memories;
    private final PlaybookPort playbook;

    AnalystRuntime(AnalystHooks owner, LlmClient llm, DiagnosisMemories memories,
                   PlaybookPort playbook) {
        this.owner = owner;
        this.llm = llm;
        this.memories = memories;
        this.playbook = playbook;
    }

    private String label() {
        return owner.displayLabel();
    }

    void begin(FlowContext ctx) {
        SESSION_CTX.set(new SessionCtx(
            ctx.<DataSession>getAs(com.jujin.agent.assess.core.KEY.DATA_SESSION),
            ctx.<TopicDataResolver>getAs(com.jujin.agent.assess.core.KEY.DATA_STORE),
            ctx.<String>getOrDefault(com.jujin.agent.assess.core.KEY.INVEST_STYLE_ID, "value"),
            ctx.<LocalDate>getAs(com.jujin.agent.assess.core.KEY.BACKTEST_DATE)));
        OUTPUT_CTX.set(new OutputState());
        REFUSAL_CTX.remove();
        String account = ctx.getAs(KEY.ACCOUNT_ID);
        LLM_SCOPE.set(LlmAccountContext.open(
            com.jujin.agent.assess.engine.DiagnosisEngine.REPLAY_ACCOUNT.equals(account)
                ? null : account));
    }

    void end() {
        var llmScope = LLM_SCOPE.get();
        LLM_SCOPE.remove();
        if (llmScope != null) llmScope.close();
        SESSION_CTX.remove();
        OUTPUT_CTX.remove();
        REFUSAL_CTX.remove();
    }

    OutputState output() { return OUTPUT_CTX.get(); }
    String summary() { var o = output(); return o == null ? null : o.summary; }
    String sentiment() { var o = output(); return o == null ? "neutral" : o.sentiment; }
    int confidence() { var o = output(); return o == null ? 50 : o.confidence; }

    DataSession currentSession() { var c = SESSION_CTX.get(); return c == null ? null : c.session(); }
    TopicDataResolver currentStore() { var c = SESSION_CTX.get(); return c == null ? null : c.store(); }
    String currentInvestStyle() { var c = SESSION_CTX.get(); return c == null ? "value" : c.investStyle(); }
    LocalDate currentAsOf() { var c = SESSION_CTX.get(); return c == null ? null : c.asOf(); }

    String modelKey() {
        if (llm == null) return "unknown";
        String m = llm.modelId();
        String p = llm.providerId();
        String model = m == null || m.isBlank() ? "unknown" : m.trim();
        String provider = p == null || p.isBlank() ? "unknown" : p.trim();
        String base = model + "@" + provider;
        String token = ModelVersion.tokenFor(model, provider);
        return token != null && token.startsWith("fp:") ? base + "#" + token.substring(3) : base;
    }

    Budgeted callWithinBudget(java.util.function.Supplier<JsonObject> work) {
        SessionCtx session = SESSION_CTX.get();
        var refusal = new java.util.concurrent.atomic.AtomicReference<String>();
        String llmAccount = LlmAccountContext.currentOrNull();   // 线程池不继承，必须显式带过去
        var future = LLM_WORKER.submit(() -> {
            SESSION_CTX.set(session);
            try (var llmScope = LlmAccountContext.open(llmAccount)) {
                return work.get();
            } finally {
                refusal.set(REFUSAL_CTX.get());
                REFUSAL_CTX.remove();
                SESSION_CTX.remove();
            }
        });
        try {
            JsonObject r = future.get(owner.budgetSeconds(), java.util.concurrent.TimeUnit.SECONDS);
            REFUSAL_CTX.set(refusal.get());
            return Budgeted.of(r);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            LOG.warn("{} 的 LLM 会话超过 {}s 预算，本次按缺失处理（不拖住管线）",
                label(), owner.budgetSeconds());
            return Budgeted.timeout();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return Budgeted.timeout();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LOG.warn("{} 的 LLM 工作线程异常：{}", label(), cause.getMessage());
            return Budgeted.timeout();
        }
    }

    void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(com.jujin.agent.assess.core.KEY.CODE);
        String name = ctx.<String>getAs(com.jujin.agent.assess.core.KEY.NAME);
        com.jujin.agent.storage.Market market =
            ctx.getAs(com.jujin.agent.assess.core.KEY.MARKET);
        begin(ctx);
        try {
            analyzeInner(ctx, t0, code, name, market);
        } finally {
            end();
        }
    }

    private void analyzeInner(FlowContext ctx, long t0, String code, String name, Market market) {
        LOG.info("{} analyst starting for {}", label(), code);

        if (!owner.supportsMarket(market)) {
            output().sentiment = "neutral";
            output().summary = owner.skipMessage(market);
            putOutput(ctx);
            ctx.put(KEY.error(owner.role()), "跳过");
            return;
        }

        // ── 分析师缓存：同账户/股票/风格/模型当天已诊断过 → 直接复用 ──
        // 命中后跳过 LLM 调用。AnalystCache 现在会拒绝“暂不可用/retry exhausted/
        // confidence=0”等失败态（读和写都拒绝），历史脏缓存不会被当日复用。
        LocalDate asOfDate = ctx.getAs(KEY.BACKTEST_DATE);
        if (asOfDate == null) asOfDate = MarketTime.today();
        String accountId = ctx.getAs(KEY.ACCOUNT_ID);
        AnalystCache.Entry cached = accountId == null ? null
            : AnalystCache.load(accountId, code, market, owner.role(), asOfDate,
                AnalystData.ctxStyleId(ctx), modelKey());
        if (cached != null) {
            output().sentiment = cached.sentiment();
            output().summary = cached.summary();
            output().confidence = cached.confidence();
            putOutput(ctx);
            LOG.info("{} analyst reused from cache for {} @{}", label(), code, asOfDate);
            return;
        }

        String context = contextFor(ctx, code, name, market);

        // 留一份已构建的上下文给**定向追问**复用：追问只是加一个问题，
        // 若重建上下文要再付一次数据/搜索的 token（实测单次追问 = 全量 19%）。
        // 这是内部传输键，不进 PipelineContract（validateNode 只校验声明过的键）。
        ctx.put(AnalystData.contextKey(owner.role()), context);

        final String prompt = context;          // 上面的拼接改了 context 的引用，lambda 要一个不变量
        Budgeted call = callWithinBudget(() -> (owner.maxAttempts() > 1)
            ? callWithRetry(prompt, name, market)
            : callOnce(prompt, name, market));
        JsonObject r = call.value();
        String refusal = takeRefusal();

        if (r != null && !AnalystData.isEmptyResult(r)) {
            output().sentiment = NodeOutput.nv(r, KEY.LLM_SENTIMENT, "neutral");
            output().summary  = NodeOutput.nv(r, KEY.LLM_SUMMARY, "");
            if (output().summary.isBlank()) {
                // LLM 返回了 JSON 但摘要为空（截断/幻觉空壳）— 按失败处理，不缓存
                LOG.warn("{} returned empty summary for {} — treating as failure", label(), code);
                output().summary = owner.failMessage();
                output().confidence = 0;
                ctx.put(KEY.error(owner.role()), "empty summary");
                putOutput(ctx);
                LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
                return;
            }
            try {
                Object c = r.get(KEY.LLM_CONFIDENCE);
                if (c != null) output().confidence = Integer.parseInt(c.toString());
            } catch (NumberFormatException ignored) {}
        } else {
            output().sentiment = "neutral";
            output().summary  = owner.failMessage();
            output().confidence = 0;
            // 拒答与"格式坏了"是两件事：前者是供应商内容策略，重新调也不会变；
            // 后者可能是提示词/模型问题。错误串会进 PM 的上下文，必须能分辨。
            // 超时是第三种：不是模型说的，是"我们不再等了"—— 也要说清楚。
            ctx.put(KEY.error(owner.role()), call.timedOut()
                ? "LLM 超时：预算 " + owner.budgetSeconds() + "s 用尽（该维度按缺失处理）"
                : refusal != null
                    ? "模型拒答（供应商内容策略）：" + refusal
                    : (r == null ? "retry exhausted" : "unparseable LLM output"));
        }
        putOutput(ctx);
        if (r != null && !AnalystData.isEmptyResult(r)) {
            // 只缓存成功结果（失败态"暂不可用"不缓存，下次重试；
            // 坏输出/空摘要同样不缓存 — 否则"无分析"会污染当日该角色缓存）
            if (accountId != null) {
                AnalystCache.save(accountId, code, market, owner.role(), asOfDate, output().summary,
                    output().sentiment, output().confidence, AnalystData.ctxStyleId(ctx), modelKey());
            }
        }
        LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
    }

    public String ask(FlowContext ctx, String question) {
        if (question == null || question.isBlank()) return "追问问题为空，未执行。";
        String code = ctx.getAs(KEY.CODE);
        String name = ctx.<String>getAs(KEY.NAME);
        Market market = ctx.getAs(KEY.MARKET);

        begin(ctx);
        try {
            // 优先复用 analyze 时已构建的上下文；没有才重建（例如被单独点名追问但本次未跑该分析师）
            String cached = ctx.getAs(AnalystData.contextKey(owner.role()));
            String context = cached != null && !cached.isBlank()
                ? cached
                : contextFor(ctx, code, name, market);
            // 用户消息的拼法在 render（纪律块追加在末尾，理由见 AnalystPrompts#followup）
            String asked = AnalystPrompts.followup(context, question);

            Budgeted call = callWithinBudget(() -> callOnce(asked, name, market));
            if (call.timedOut()) {
                return label() + "未能回答（超时 " + owner.budgetSeconds()
                    + "s，已放弃这次追问）。可以基于已有报告继续判断。";
            }
            JsonObject r = call.value();
            if (r == null) {
                return label() + "未能回答（LLM 调用失败）。可以基于已有报告继续判断。";
            }
            String answer = NodeOutput.nv(r, "llm_followup_answer", "");
            if (answer.isBlank()) {
                return label() + "未能回答（返回为空）。可以基于已有报告继续判断。";
            }
            String conf = NodeOutput.nv(r, "llm_followup_confidence", "medium");
            return label() + "答（置信 " + conf + "）：" + answer;
        } catch (RuntimeException e) {
            LOG.warn("{} follow-up failed: {}", label(), e.getMessage());
            return label() + "追问失败：" + e.getMessage();
        } finally {
            end();
        }
    }


    String contextFor(FlowContext ctx, String code, String name, Market market) {
        var sections = new ArrayList<PromptSection>();
        if (memories != null) {
            PromptSections.add(sections, "history",
                memories.of(ctx).getAnalystContextForPrompt(code, owner.role()));
        }
        PromptSections.add(sections, "playbook", playbookLines(ctx));
        PromptSections.add(sections, "style", AnalystData.stylePreface(ctx));
        PromptSections.add(sections, "data", owner.buildContext(ctx, code, name, market));
        return PromptSections.assemble("", sections);
    }

    private String playbookLines(FlowContext ctx) {
        if (playbook == null) return "";
        String accountId = ctx.getAs(KEY.ACCOUNT_ID);
        if (accountId == null || accountId.isBlank()
                || com.jujin.agent.assess.engine.DiagnosisEngine.REPLAY_ACCOUNT.equals(accountId)) {
            return "";
        }
        try {
            var lines = playbook.activeLines(accountId, owner.role());
            return lines.isEmpty() ? "" : String.join("\n", lines);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void putOutput(FlowContext ctx) {
        NodeOutput.put(ctx, owner.role(), output().summary, output().sentiment);
        if (output().confidence >= 0) {
            ctx.put(KEY.confidence(owner.role()), output().confidence);
        }
    }

    String takeRefusal() {
        String r = REFUSAL_CTX.get();
        REFUSAL_CTX.remove();
        return r;
    }

    JsonObject callOnce(String context, String name, com.jujin.agent.storage.Market market) {
        try {
            return owner.callLlm(context, name, market);
        } catch (LlmRefusalException e) {
            LOG.warn("{} 被模型端拒答：{}", label(), e.getMessage());
            REFUSAL_CTX.set(e.getMessage());
            return null;
        } catch (Exception e) {
            LOG.warn("{} analysis failed: {}", label(),
                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return null;
        }
    }

    JsonObject callWithRetry(String context, String name, com.jujin.agent.storage.Market market) {
        int attempts = owner.maxAttempts();
        for (int a = 0; a < attempts; a++) {
            try {
                return owner.callLlm(context, name, market);
            } catch (LlmRefusalException e) {
                if (a + 1 < attempts) {
                    LOG.warn("{} 被模型端拒答，重试一次：{}", label(), e.getMessage());
                    continue;
                }
                LOG.warn("{} 连续被模型端拒答，本维度缺失：{}", label(), e.getMessage());
                REFUSAL_CTX.set(e.getMessage());
                return null;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.contains("empty content") || msg.contains("truncated")) {
                    LOG.warn("{} 客户端阶梯已用完（空内容/截断），不再重试：{}", label(), msg);
                    return null;
                }
                boolean transientError = AnalystData.transientError(e.getMessage());
                if (a == 0) {
                    LOG.warn("{} retrying{}: {}", label(),
                        transientError ? "（瞬时故障，1500ms 后）" : "", e.getMessage());
                    if (transientError) {
                        try { Thread.sleep(1500); }
                        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                } else {
                    LOG.error("{} failed after {} attempts", label(), attempts, e);
                }
            }
        }
        return null;
    }
}
