package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.contract.PipelineContract;

import com.jujin.agent.assess.render.AnalystPrompts;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.assess.store.AnalystCache;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Template-method base for analyst implementations.
 *
 * <p>Subclasses implement only the hook methods:
 * {@link #buildContext}, {@link #callLlm}, {@link #prompt}, {@link #failMessage}.
 * The analyze() skeleton (timing, ctx extraction, memories, error handling,
 * NodeOutput.put) is handled here.
 */
public abstract class AnalystBase implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystBase.class);

    protected final LlmClient fastLlm;
    protected final DiagnosisMemories memories;

    /**
     * 输出上下文（线程绑定）— 与 SESSION_CTX 对称。
     *
     * <p>修复：旧实现 mySummary/mySentiment/myConfidence 是容器单例的实例字段，
     * 并发诊断在"写字段"与"NodeOutput.put 读回"之间存在跨诊断脏写窗口 —
     * A 股诊断可能把 B 股的摘要写进 A 的 ctx（低概率跨股结果污染）。
     * 输出改走 ThreadLocal 后彻底无实例字段。
     */
    private static final ThreadLocal<OutputState> OUTPUT_CTX = new ThreadLocal<>();

    /**
     * 本节点被模型端**拒答**的原话（没有拒答就是 null）。
     *
     * <p>为什么用 ThreadLocal 而不是改 {@code callLlm} 的返回类型：拒答与"格式坏了"最终
     * 都表现为"没拿到 JSON"，差别只在**怎么解释**。为解释去改所有调用签名不值得，
     * 而这条信息必须能到达错误串（它进 PM 的上下文）—— 与分析输出一样是线程绑定的一次性事实。
     */
    private static final ThreadLocal<String> REFUSAL_CTX = new ThreadLocal<>();

    /** 当前诊断的输出状态（线程绑定）。 */
    private static final class OutputState {
        String summary;
        String sentiment = "neutral";
        int confidence = 50;
    }

    private static OutputState out() { return OUTPUT_CTX.get(); }

    /**
     * 每诊断线程绑定的会话上下文（session/store/investStyle）。
     *
     * <p>修复：分析师是容器单例，若用实例字段保存 currentSession/currentInvestStyle，
     * 并发诊断（/stream、/trend、批量重放）会互相覆盖 —— A 股诊断的 callLlm 在
     * LLM 调用间隙可能读到 B 股写入的 session，把另一只股票的数据拼进 prompt
     * （跨股数据污染）。callLlm/prompt 均在 analyze() 同线程内同步调用，
     * ThreadLocal 即可完全隔离。
     */
    private static final ThreadLocal<SessionCtx> SESSION_CTX = new ThreadLocal<>();

    /**
     * 单个分析师**整次 LLM 会话**的预算（秒）—— 超时按缺失处理，不拖住整条管线。
     *
     * <h2>为什么必须有</h2>
     * 一次 {@code chatStructured} 内部有自己的阶梯（空内容最多 3 次，每次 150s deadline），
     * 外面还套着分析师级的 {@link #maxAttempts()}（基本面 = 3）。最坏情况是
     * 3 × 3 × 150s ≈ 22 分钟没有任何输出。
     *
     * <p>2026-11-11 真模型实跑抓到的正是这个形态：旧实例上「基本面 analyst starting」
     * 之后再没有 done，六个同批分析师早就完成了，整条诊断因此停在原地 —— 前端只有
     * 一个不再变化的进度条，HTTP 请求也没有回音。
     *
     * <p>超时**不是**再等一轮：这一维按缺失处理（降级文案 + error 锚点 → SSE error 事件），
     * 管线继续跑。一条挂住的连接不该决定整次诊断的结局。
     */
    private static final com.jujin.freeway.ioc.symbol.SymbolSpec<Integer> BUDGET_SECONDS =
        com.jujin.freeway.ioc.symbol.SymbolSpec.of("LLM_ANALYST_TIMEOUT_SECONDS", Integer.class, 240,
            Integer::parseInt);

    /** 预算的生效值（环境变量覆盖，下限 10s —— 再短会把正常调用剪掉）。 */
    private static final int ANALYST_BUDGET_SECONDS = resolveBudget();

    private static int resolveBudget() {
        try {
            return Math.max(10, BUDGET_SECONDS.parse(
                com.jujin.agent.storage.EnvCascade.resolve(BUDGET_SECONDS.key())));
        } catch (IllegalArgumentException e) {
            return BUDGET_SECONDS.defaultValue();
        }
    }

    /**
     * LLM 调用跑在这里 —— 虚拟线程按任务创建，超时后立刻放手（不占平台线程）。
     *
     * <p>为什么不是 {@code future.orTimeout} 之类：我们要的是"**不再等**这个结果"，
     * 而不是"把调用杀掉"——底层 HTTP 有自己的 150s deadline，会自己收尾并归还
     * 全局并发槽位；这里只负责让节点在一个上界内返回。
     */
    private static final java.util.concurrent.ExecutorService LLM_WORKER =
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /** 每诊断上下文快照。 */
    protected record SessionCtx(DataSession session, TopicDataResolver store, String investStyle,
                                LocalDate asOf) {}

    /** 当前诊断的 DataSession（线程绑定，无则 null）。 */
    protected DataSession currentSession() {
        var c = SESSION_CTX.get();
        return c != null ? c.session() : null;
    }

    /** 当前诊断的 TopicDataResolver（线程绑定，无则 null）。 */
    protected TopicDataResolver currentStore() {
        var c = SESSION_CTX.get();
        return c != null ? c.store() : null;
    }

    /** 当前诊断的投资风格 id（线程绑定，缺省 value）。 */
    protected String currentInvestStyle() {
        var c = SESSION_CTX.get();
        return c != null ? c.investStyle() : "value";
    }

    /** 当前诊断的 as-of 日期（线程绑定；回测/历史模式非 null，实时模式 null）。 */
    protected LocalDate currentAsOf() {
        var c = SESSION_CTX.get();
        return c != null ? c.asOf() : null;
    }

    /** 心法库（active 条目进 context）。可空：回测/离线/测试场景。 */
    protected final PlaybookPort playbook;

    protected AnalystBase(LlmClient fastLlm, DiagnosisMemories memories) {
        this(fastLlm, memories, (PlaybookPort) null);
    }

    /**
     * @param playbook 心法库（可空：测试/离线场景）。**注入位置在 context 而不是 system prompt** ——
     *                 system prompt 是岗位说明，心法是近期经验，混在一起会让岗位漂移。
     */
    protected AnalystBase(LlmClient fastLlm, DiagnosisMemories memories, PlaybookPort playbook) {
        this.fastLlm = fastLlm;
        this.memories = memories;
        this.playbook = playbook;
    }

    @Override public String summary()  { var o = out(); return o != null ? o.summary : null; }
    @Override public String sentiment() { var o = out(); return o != null ? o.sentiment : "neutral"; }
    /** Analyst's self-assessed confidence (0-100). */
    public int confidence() { var o = out(); return o != null ? o.confidence : 50; }

    /* ── Template method ────────────────────────────────────── */

    @Override
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code  = ctx.getAs(KEY.CODE);
        String name  = ctx.<String>getAs(KEY.NAME);
        Market market = ctx.getAs(KEY.MARKET);
        // 线程绑定会话上下文（见 SESSION_CTX 注释 — 防止并发诊断串扰）
        SESSION_CTX.set(new SessionCtx(
            ctx.<DataSession>getAs(KEY.DATA_SESSION),
            ctx.<TopicDataResolver>getAs(KEY.DATA_STORE),
            ctx.<String>getOrDefault(KEY.INVEST_STYLE_ID, "value"),
            ctx.<LocalDate>getAs(KEY.BACKTEST_DATE)));
        OUTPUT_CTX.set(new OutputState());
        try {
            analyzeInner(ctx, t0, code, name, market);
        } finally {
            SESSION_CTX.remove();
            OUTPUT_CTX.remove();
        }
    }

    private void analyzeInner(FlowContext ctx, long t0, String code, String name, Market market) {
        LOG.info("{} analyst starting for {}", label(), code);

        if (!supportsMarket(market)) {
            out().sentiment = "neutral";
            out().summary = skipMessage(market);
            NodeOutput.put(ctx, this);
            ctx.put(KEY.error(node()), "跳过");
            return;
        }

        // ── 分析师缓存：同账户/股票/风格/模型当天已诊断过 → 直接复用 ──
        // 命中后跳过 LLM 调用。AnalystCache 现在会拒绝“暂不可用/retry exhausted/
        // confidence=0”等失败态（读和写都拒绝），历史脏缓存不会被当日复用。
        LocalDate asOfDate = ctx.getAs(KEY.BACKTEST_DATE);
        if (asOfDate == null) asOfDate = LocalDate.now();
        String accountId = ctx.getAs(KEY.ACCOUNT_ID);
        AnalystCache.Entry cached = accountId == null ? null
            : AnalystCache.load(accountId, code, market, node(), asOfDate,
                ctxStyleId(ctx), modelKey());
        if (cached != null) {
            out().sentiment = cached.sentiment();
            out().summary = cached.summary();
            out().confidence = cached.confidence();
            NodeOutput.put(ctx, this);
            LOG.info("{} analyst reused from cache for {} @{}", label(), code, asOfDate);
            return;
        }

        String context = contextFor(ctx, code, name, market);

        // 留一份已构建的上下文给**定向追问**复用：追问只是加一个问题，
        // 若重建上下文要再付一次数据/搜索的 token（实测单次追问 = 全量 19%）。
        // 这是内部传输键，不进 PipelineContract（validateNode 只校验声明过的键）。
        ctx.put(contextKey(role()), context);

        REFUSAL_CTX.remove();
        final String prompt = context;          // 上面的拼接改了 context 的引用，lambda 要一个不变量
        Budgeted call = callWithinBudget(() -> (maxAttempts() > 1)
            ? callLlmWithRetry(prompt, name, market)
            : callLlmOnce(prompt, name, market));
        JsonObject r = call.value();
        String refusal = REFUSAL_CTX.get();
        REFUSAL_CTX.remove();

        if (r != null && !isEmptyResult(r)) {
            out().sentiment = NodeOutput.nv(r, KEY.LLM_SENTIMENT, "neutral");
            out().summary  = NodeOutput.nv(r, KEY.LLM_SUMMARY, "");
            if (out().summary.isBlank()) {
                // LLM 返回了 JSON 但摘要为空（截断/幻觉空壳）— 按失败处理，不缓存
                LOG.warn("{} returned empty summary for {} — treating as failure", label(), code);
                out().summary = failMessage();
                out().confidence = 0;
                ctx.put(KEY.error(node()), "empty summary");
                NodeOutput.put(ctx, this);
                LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
                return;
            }
            try {
                Object c = r.get(KEY.LLM_CONFIDENCE);
                if (c != null) out().confidence = Integer.parseInt(c.toString());
            } catch (NumberFormatException ignored) {}
        } else {
            out().sentiment = "neutral";
            out().summary  = failMessage();
            out().confidence = 0;
            // 拒答与"格式坏了"是两件事：前者是供应商内容策略，重新调也不会变；
            // 后者可能是提示词/模型问题。错误串会进 PM 的上下文，必须能分辨。
            // 超时是第三种：不是模型说的，是"我们不再等了"—— 也要说清楚。
            ctx.put(KEY.error(node()), call.timedOut()
                ? "LLM 超时：预算 " + budgetSeconds() + "s 用尽（该维度按缺失处理）"
                : refusal != null
                    ? "模型拒答（供应商内容策略）：" + refusal
                    : (r == null ? "retry exhausted" : "unparseable LLM output"));
        }
        NodeOutput.put(ctx, this);
        if (r != null && !isEmptyResult(r)) {
            // 只缓存成功结果（失败态"暂不可用"不缓存，下次重试；
            // 坏输出/空摘要同样不缓存 — 否则"无分析"会污染当日该角色缓存）
            if (accountId != null) {
                AnalystCache.save(accountId, code, market, node(), asOfDate, out().summary,
                    out().sentiment, out().confidence, ctxStyleId(ctx), modelKey());
            }
        }
        LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
    }

    // ── 定向追问（ask_analyst）────────────────────────────────

    /**
     * **定向追问** —— 带着一个具体问题重新唤起本分析师，**不写任何 ctx 键**。
     *
     * <h2>为什么要"不写 ctx"</h2>
     * 管线契约（{@code PipelineContract.produced()}）是**静态声明**：
     * 每个节点一套键，启动时校验"被消费的键都有生产者"。
     * 如果追问结果写回 {@code KEY.summary(role)}，原始快照会被悄悄改写 ——
     * 历史、缓存指纹、回放全部失真；如果另开 {@code KEY.followup(role, n)}，
     * n 不可穷举会让那道启动校验失效。
     *
     * <p>所以追问的答案**只回到调用方的 LLM 对话里**（工具返回值语义），
     * 契约零改动、快照不变、回放不受影响。
     *
     * <p>线程绑定（{@code SESSION_CTX} / {@code OUTPUT_CTX}）与 {@link #analyze} 一致 ——
     * {@code buildContext} 依赖它们取数据会话；但不设置 {@code OUTPUT_CTX} 的产出。
     *
     * @return 一句话答案（失败时返回可读原因，**不抛**：追问失败不该打断 manager）
     */
    @Override
    public String ask(FlowContext ctx, String question) {
        if (question == null || question.isBlank()) return "追问问题为空，未执行。";
        String code = ctx.getAs(KEY.CODE);
        String name = ctx.<String>getAs(KEY.NAME);
        Market market = ctx.getAs(KEY.MARKET);

        SESSION_CTX.set(new SessionCtx(
            ctx.<DataSession>getAs(KEY.DATA_SESSION),
            ctx.<TopicDataResolver>getAs(KEY.DATA_STORE),
            ctx.<String>getOrDefault(KEY.INVEST_STYLE_ID, "value"),
            ctx.<LocalDate>getAs(KEY.BACKTEST_DATE)));
        try {
            // 优先复用 analyze 时已构建的上下文；没有才重建（例如被单独点名追问但本次未跑该分析师）
            String cached = ctx.getAs(contextKey(role()));
            String context = cached != null && !cached.isBlank()
                ? cached
                : contextFor(ctx, code, name, market);
            // 用户消息的拼法在 render（纪律块追加在末尾，理由见 AnalystPrompts#followup）
            String asked = AnalystPrompts.followup(context, question);

            Budgeted call = callWithinBudget(() -> callLlmOnce(asked, name, market));
            if (call.timedOut()) {
                return label() + "未能回答（超时 " + budgetSeconds()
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
            SESSION_CTX.remove();
        }
    }

    /** LLM 返回空对象（非 JSON/解析兜底产物）视为失败。 */
    private static boolean isEmptyResult(JsonObject r) {
        if (r == null) return true;
        try {
            return r.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private JsonObject callLlmOnce(String context, String name, Market market) {
        try {
            return callLlm(context, name, market);
        } catch (com.jujin.agent.assess.llm.LlmRefusalException e) {
            LOG.warn("{} 被模型端拒答：{}", label(), e.getMessage());
            REFUSAL_CTX.set(e.getMessage());
            return null;
        } catch (Exception e) {
            // 中断（预算到点被取消）的 message 是 null —— 只打 null 会让人以为"没原因"，
            // 而这条日志正是事后判断"是超时还是网络错"的依据
            LOG.warn("{} analysis failed: {}", label(),
                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return null;
        }
    }

    /** 瞬时故障的重试间隔 —— 429/5xx 紧跟一次立刻重试，多半还是同样的结果。 */
    private static final long RETRY_BACKOFF_MS = 1500;

    /**
     * 这个错误值得"等一下再试"吗。
     *
     * <p>依据来自拒答/故障桩的实跑（2026-11-11）：429 的重试在 **2.8 秒**内就打出去了
     * （请求本身耗时），对真正的限流毫无意义；而超时那次重试又恰好赶在连接还是坏的时候。
     * 判据只认明确的瞬时信号（429/5xx/超时），其余错误保持原样 —— 不做无差别退避。
     */
    static boolean transientError(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(java.util.Locale.ROOT);
        for (String marker : new String[]{"429", " 500", " 502", " 503", " 504",
                "timed out", "deadline exceeded", "connection reset", "empty body"}) {
            if (m.contains(marker)) return true;
        }
        return false;
    }

    private static void backoff() {
        try {
            Thread.sleep(RETRY_BACKOFF_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private JsonObject callLlmWithRetry(String context, String name, Market market) {
        int attempts = maxAttempts();
        for (int a = 0; a < attempts; a++) {
            try {
                return callLlm(context, name, market);
            } catch (com.jujin.agent.assess.llm.LlmRefusalException e) {
                // 拒答**不是**确定性的：同一提示词在另一时刻能通过（2026-11-11 实测：
                // 08:28 的 full 深挖被拒，08:45 用同一段提示词直接调又正常返回）。
                // 所以给它一次重试机会（总量仍受 maxAttempts 约束），两次都被拒才认定本维度缺失。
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
                    // 这两类错误客户端内部已经走过完整阶梯（空内容：3 次带退避；截断：抬预算到顶）。
                    // 从分析师这层再重试一次，等于把同一条阶梯从头再走一遍 ——
                    // 实测（截断/空内容桩，2026-11-11）都是 6 次调用换同一个结果。
                    LOG.warn("{} 客户端阶梯已用完（空内容/截断），不再重试：{}", label(), msg);
                    return null;
                }
                boolean transientError = transientError(e.getMessage());
                if (a == 0) {
                    LOG.warn("{} retrying{}: {}", label(),
                        transientError ? "（瞬时故障，" + RETRY_BACKOFF_MS + "ms 后）" : "",
                        e.getMessage());
                    if (transientError) backoff();
                } else {
                    LOG.error("{} failed after {} attempts", label(), attempts, e);
                }
            }
        }
        return null;
    }

    // ── 预算 ─────────────────────────────────────────────────

    /**
     * 缓存键里的"谁产出的"——**模型 + 网关**。
     *
     * <p>只带模型不够：故障桩那次模型名与真实一致（都是默认模型），区别只在 base URL。
     * 任何一处为空都统一写 unknown，保证键稳定可读。
     */
    String modelKey() {
        if (fastLlm == null) return "unknown";
        String m = fastLlm.modelId();
        String p = fastLlm.providerId();
        String model = m == null || m.isBlank() ? "unknown" : m.trim();
        String provider = p == null || p.isBlank() ? "unknown" : p.trim();
        String base = model + "@" + provider;
        // 供应商给了指纹才拼进键：回显模型与配置模型通常相同，拼进去只是同一件事写两遍。
        // 指纹变化 ⇒ 键变化 ⇒ 旧条目失联（这正是要的效果）。
        String token = com.jujin.agent.assess.core.ModelVersion.tokenFor(model, provider);
        return token != null && token.startsWith("fp:") ? base + "#" + token.substring(3) : base;
    }

    /** 本分析师的 LLM 预算（秒）。测试覆盖成 1 秒来钉住超时路径。 */
    protected int budgetSeconds() { return ANALYST_BUDGET_SECONDS; }

    /**
     * 一次 LLM 会话的结果：值、或"预算用尽"。
     *
     * <p>为什么把超时和"调用失败返回 null"分开：两者在 ctx 里的解释不同 ——
     * 一个是"等太久了"，一个是"模型/网络说了不行"，错误串要能分辨（它会进 PM 的上下文）。
     */
    protected record Budgeted(JsonObject value, boolean timedOut) {
        static Budgeted of(JsonObject v) { return new Budgeted(v, false); }
        static Budgeted timeout()      { return new Budgeted(null, true); }
    }

    /**
     * 在预算内跑一次 LLM 会话（可含重试）。
     *
     * <p>线程绑定的状态**显式带过去**：{@code SESSION_CTX}（追问型分析师要在 callLlm 里读
     * 数据会话）由调用线程复制进工作线程；{@code REFUSAL_CTX} 由工作线程写、成功时再复制回来
     * —— 拒答原话是"这次调用的事实"，漏掉它错误串就退化成"解析失败"。
     *
     * <p>超时只做两件事：取消（让底层 HTTP 尽快收尾）和交回一个标记。**不在调用线程上
     * 写任何节点输出** —— 输出的写点仍全部留在 {@link #analyzeInner}，避免"工作线程还在跑，
     * 主线程已经写了降级结果"的竞态。
     */
    protected Budgeted callWithinBudget(java.util.function.Supplier<JsonObject> work) {
        SessionCtx session = SESSION_CTX.get();
        var refusal = new java.util.concurrent.atomic.AtomicReference<String>();
        var future = LLM_WORKER.submit(() -> {
            SESSION_CTX.set(session);
            try {
                return work.get();
            } finally {
                refusal.set(REFUSAL_CTX.get());
                REFUSAL_CTX.remove();
                SESSION_CTX.remove();
            }
        });
        try {
            JsonObject r = future.get(budgetSeconds(), java.util.concurrent.TimeUnit.SECONDS);
            REFUSAL_CTX.set(refusal.get());
            return Budgeted.of(r);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            LOG.warn("{} 的 LLM 会话超过 {}s 预算，本次按缺失处理（不拖住管线）",
                label(), budgetSeconds());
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

    /* ── Hook methods ───────────────────────────────────────── */

    /** Build the LLM context string from raw ctx data. */
    protected abstract String buildContext(FlowContext ctx, String code, String name, Market market);

    /** Execute the LLM call and return the parsed JSON response. */
    protected abstract JsonObject callLlm(String context, String name, Market market) throws Exception;

    /**
     * 岗位说明（提示词正文）—— 按角色从 {@link AnalystPrompts} 取。
     *
     * <p>正文不再住在这个类体系里：措辞与"取什么数据、怎么算"是两种变更理由，
     * 挤在一个文件里会让改一句话也要重新评审节点代码。分析师想换说法就改 render。
     */
    protected final String prompt(Market m) {
        return AnalystPrompts.forRole(role(), m, currentInvestStyle());
    }

    /** 流派导语 — 分析师按"本流派对自己维度的权重与触发变量"组织结论，
     *  不再向中立视角输出（同一下游权重体系，证据侧与决策侧对齐）。 */
    /** 缓存键的风格维度 — 与 stylePreface 的导语同源（无档案时归 default）。 */
    static String ctxStyleId(FlowContext ctx) {
        String id = ctx.<String>getAs(KEY.INVEST_STYLE_ID);
        return id != null ? id : "";
    }

    /**
     * 分析师上下文的分段装配：记忆 → 心法 → 流派导语 → 本角色的数据正文。
     *
     * <p>顺序与原实现一致（后加的段落更靠近模型要回答的问题），但不再用
     * {@code "\n\n---\n\n"} 手工拼接；所有段落由 {@link PromptSections} 统一分隔。
     */
    private String contextFor(FlowContext ctx, String code, String name, Market market) {
        var sections = new ArrayList<PromptSection>();
        if (memories != null) {
            PromptSections.add(sections, "history",
                memories.of(ctx).getAnalystContextForPrompt(code, node()));
        }
        PromptSections.add(sections, "playbook", playbookLines(ctx));
        PromptSections.add(sections, "style", stylePreface(ctx));
        PromptSections.add(sections, "data", buildContext(ctx, code, name, market));
        return PromptSections.assemble("", sections);
    }

    public static String stylePreface(FlowContext ctx) {
        String s = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, "");
        return s.isBlank() ? "" : PromptMarkdown.load(
            AnalystBase.class, "prompts/analyst-style.md", Map.of("style", s));
    }

    /**
     * 分析师 system prompt = 角色正文 + 共用输出纪律。
     *
     * <p>装配（纪律块在前、上限在后）不在这个类里 —— 它是全管线的规矩，
     * 见 {@link SystemPrompts#system}。这里只回答"这个角色说什么"。
     */
    protected final String systemPrompt(Market m) {
        return AnalystPrompts.systemFor(role(), m, currentInvestStyle());
    }

    /** Fallback message when LLM call fails. */
    /**
     * 该角色当前生效的心法（没有就空串）。
     *
     * <p>账户取自 {@code KEY.ACCOUNT_ID}；回测/重放（`_replay`）**不注入** ——
     * 历史重放必须与当时一致，不能拿今天的经验改判历史。
     */
    private String playbookLines(FlowContext ctx) {
        if (playbook == null) return "";
        String accountId = ctx.getAs(KEY.ACCOUNT_ID);
        if (accountId == null || accountId.isBlank()
                || com.jujin.agent.assess.engine.DiagnosisEngine.REPLAY_ACCOUNT.equals(accountId)) {
            return "";
        }
        try {
            var lines = playbook.activeLines(accountId, role());
            return lines.isEmpty() ? "" : String.join("\n", lines);
        } catch (RuntimeException e) {
            return "";
        }
    }

    protected abstract String failMessage();

    /** 市场可用性由 RoleCatalog 统一声明，避免分析师实现和角色目录各写一份。 */
    protected boolean supportsMarket(Market m) {
        return RoleCatalog.STANDARD.find(role())
            .map(spec -> spec.supportsMarket(m))
            .orElse(true);
    }

    /** Message when the market is not supported. */
    protected String skipMessage(Market m) { return ""; }

    /** Max LLM call attempts (default 1 — single try). */
    protected int maxAttempts() { return 1; }

    /**
     * Declare data requirements for this analyst.
     * Each DataSpec describes what topic, how fresh, and minimum items needed.
     * Override in subclasses to declare per-analyst data contracts.
     * Default: empty (no additional data requirements).
     */
    protected List<DataSpec> dataSpecs() { return List.of(); }

    // ── Shared utilities for subclasses ────────────────────────

    /**
     * Filter data items by stockCode, rejecting items that belong to a different stock.
     * Items with null/blank stockCode are allowed through (legacy data, no identity).
     * Logs a warning for each cross-stock item filtered out.
     */
    /** 会话数据护栏 — collect 必须注入 session/store；缺失即管线破损，响亮失败。 */
    static TopicDataResolver requireStore(DataSession session, TopicDataResolver store) {
        if (session == null || store == null) {
            throw new IllegalStateException(
                "DataSession/DataStore 未就绪 — core:collect 必须先于分析师节点运行");
        }
        return store;
    }

    protected static List<DataItem> filterByCode(List<DataItem> items, String code) {
        if (items == null || items.isEmpty()) return List.of();
        if (code == null) return items; // no filter possible
        return items.stream().filter(item -> {
            String sc = item.stockCode();
            if (sc == null || sc.isBlank()) return true; // legacy — let through
            boolean match = sc.equals(code);
            if (!match)
                LOG.warn("Cross-stock data filtered: item for {} in diagnosis of {}", sc, code);
            return match;
        }).toList();
    }

    /**
     * Prepend a stock identity anchor to the prompt context so the LLM knows
     * exactly which stock the data belongs to.
     */
    // ── 输入预算（实测驱动）────────────────────────────────

    /**
     * 每个分析师进 prompt 的**数据条数上限**。
     *
     * <p>实测：6 个分析师各 13–16k prompt tokens，占全诊断 63%。
     * 而下游真正消费的只是分析师产出的 `llm_summary`（≤200 字）——
     * 第 13 条之后的新闻/数据对最终结论几乎无贡献，纯粹在付 token。
     *
     * <p>12 条的取法：按可信度排序后取前 12，覆盖"官方公告 + 主流媒体 + 若干门户"。
     */
    public static final int MAX_ITEMS_PER_ANALYST = 12;

    /**
     * 单条内容的**字符上限**。
     *
     * <p>数据源常返回整篇公告/研报正文（数千字）。分析师需要的是"发生了什么 + 关键数字"，
     * 不是全文。400 字约等于 3–5 句，足够判断事件性质。
     */
    public static final int MAX_ITEM_CONTENT_CHARS = 400;

    /**
     * 追问上下文在 ctx 里的键。
     *
     * <p>刻意**不放进 {@code KEY}**：它是分析师与自身追问之间的传输细节，
     * 不是管线契约的一部分（`PipelineContract` 只声明节点间产物），
     * 而 `validateNode` 也只校验声明过的键 —— 额外键不影响校验。
     */
    public static String contextKey(String role) {
        return "analyst_ctx::" + role;
    }

    /** 按预算裁剪：先按可信度降序取前 N 条（不改调用方顺序语义）。 */
    public static List<DataItem> budget(List<DataItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        return items.stream()
            .sorted(java.util.Comparator.comparingInt(DataItem::credibility).reversed())
            .limit(MAX_ITEMS_PER_ANALYST)
            .toList();
    }

    /** 单条格式化（content 截断到 {@link #MAX_ITEM_CONTENT_CHARS}）。 */
    public static String formatItem(DataItem item) {
        if (item == null) return "";
        String head = "[" + item.category() + " | " + item.source()
            + (item.stockCode() != null && !item.stockCode().isBlank() ? " | " + item.stockCode() : "")
            + " | cred:" + item.credibility() + "/10 | " + item.timestamp() + "]\n";
        return head + truncate(item.content(), MAX_ITEM_CONTENT_CHARS);
    }

    /** 内容截断（保留开头 —— 数据源的结论通常在开头）。 */
    public static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    protected static String anchor(String name, String code) {
        if (name == null || name.isBlank()) return "";
        return "分析对象: " + name + (code != null ? "(" + code + ")" : "") + "\n\n";
    }

    /**
     * 增强版 anchor — 注入 StockInfo 分类元数据（行业/板块/概念）。
     *
     * <p>LLM 不仅知道分析的是哪只股票，还能直接获得行业归属、交易板块和概念标签，
     * 无需从非结构化新闻中推断。生成格式：
     * <pre>
     * 分析对象: 贵州茅台(600519)
     * 行业: 白酒 | 上交所主板 | 地区: 贵州
     * 概念: 国企改革, 大消费, MSCI概念
     * </pre>
     */
    protected static String anchor(com.jujin.agent.storage.StockIdentity identity,
                                   com.jujin.agent.storage.StockInfo info) {
        if (identity == null || identity.name() == null || identity.name().isBlank()) return "";
        var sb = new StringBuilder("分析对象: ")
            .append(identity.name()).append("(").append(identity.code()).append(")");
        if (info != null) {
            boolean hasIndustry = info.industry() != null && !info.industry().isBlank();
            sb.append("\n行业: ").append(hasIndustry ? info.industry() : "未知");
            sb.append(" | ").append(info.board().label());
            if (!info.area().isBlank())
                sb.append(" | 地区: ").append(info.area());
            if (!info.conceptTags().isEmpty())
                sb.append("\n概念: ").append(String.join(", ", info.conceptTags()));
        }
        return sb.append("\n\n").toString();
    }
}
