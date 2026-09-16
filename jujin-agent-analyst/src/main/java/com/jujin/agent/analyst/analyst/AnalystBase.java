package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.PromptRules;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.agent.analyst.AnalystCache;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import java.time.LocalDate;
import java.util.List;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Template-method base for analyst implementations.
 *
 * <p>Subclasses implement only the hook methods:
 * {@link #buildContext}, {@link #callLlm}, {@link #prompt}, {@link #failMessage}.
 * The analyze() skeleton (timing, ctx extraction, memory, error handling,
 * NodeOutput.put) is handled here.
 */
public abstract class AnalystBase implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystBase.class);

    protected final LlmClient fastLlm;
    protected final DiagnosisMemory memory;

    /**
     * 输出上下文（线程绑定）— 与 SESSION_CTX 对称。
     *
     * <p>修复：旧实现 mySummary/mySentiment/myConfidence 是容器单例的实例字段，
     * 并发诊断在"写字段"与"NodeOutput.put 读回"之间存在跨诊断脏写窗口 —
     * A 股诊断可能把 B 股的摘要写进 A 的 ctx（低概率跨股结果污染）。
     * 输出改走 ThreadLocal 后彻底无实例字段。
     */
    private static final ThreadLocal<OutputState> OUTPUT_CTX = new ThreadLocal<>();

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

    /** 每诊断上下文快照。 */
    protected record SessionCtx(DataSession session, LocalDataStore store, String investStyle,
                                LocalDate asOf) {}

    /** 当前诊断的 DataSession（线程绑定，无则 null）。 */
    protected DataSession currentSession() {
        var c = SESSION_CTX.get();
        return c != null ? c.session() : null;
    }

    /** 当前诊断的 LocalDataStore（线程绑定，无则 null）。 */
    protected LocalDataStore currentStore() {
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

    protected AnalystBase(LlmClient fastLlm, DiagnosisMemory memory) {
        this.fastLlm = fastLlm;
        this.memory = memory;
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
            ctx.<LocalDataStore>getAs(KEY.DATA_STORE),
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

        // ── 分析师缓存：当天同股票已诊断过 → 直接复用（分析师输出与 investStyle 无关）──
        // 命中后跳过 LLM 调用。注意：AnalystCache.load 只校验摘要非空 —
        // 旧版本可能写入过"暂不可用"内容，历史脏缓存会被当日复用（新写入均在成功分支，不会再脏）。
        LocalDate asOfDate = ctx.getAs(KEY.BACKTEST_DATE);
        if (asOfDate == null) asOfDate = LocalDate.now();
        AnalystCache.Entry cached = AnalystCache.load(code, market, node(), asOfDate, ctxStyleId(ctx));
        if (cached != null) {
            out().sentiment = cached.sentiment();
            out().summary = cached.summary();
            out().confidence = cached.confidence();
            NodeOutput.put(ctx, this);
            LOG.info("{} analyst reused from cache for {} @{}", label(), code, asOfDate);
            return;
        }

        String context = stylePreface(ctx) + buildContext(ctx, code, name, market);
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, node());
            if (!hist.isBlank())
                context = hist + "\n\n---\n\n" + context;
        }

        JsonObject r = (maxAttempts() > 1)
            ? callLlmWithRetry(context, name, market)
            : callLlmOnce(context, name, market);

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
            ctx.put(KEY.error(node()), r == null ? "retry exhausted" : "unparseable LLM output");
        }
        NodeOutput.put(ctx, this);
        if (r != null && !isEmptyResult(r)) {
            // 只缓存成功结果（失败态"暂不可用"不缓存，下次重试；
            // 坏输出/空摘要同样不缓存 — 否则"无分析"会污染当日该角色缓存）
            AnalystCache.save(code, market, node(), asOfDate, out().summary, out().sentiment, out().confidence, ctxStyleId(ctx));
        }
        LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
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
        } catch (Exception e) {
            LOG.warn("{} analysis failed: {}", label(), e.getMessage());
            return null;
        }
    }

    private JsonObject callLlmWithRetry(String context, String name, Market market) {
        int attempts = maxAttempts();
        for (int a = 0; a < attempts; a++) {
            try {
                return callLlm(context, name, market);
            } catch (Exception e) {
                if (a == 0)
                    LOG.warn("{} retrying: {}", label(), e.getMessage());
                else
                    LOG.error("{} failed after {} attempts", label(), attempts, e);
            }
        }
        return null;
    }

    /* ── Hook methods ───────────────────────────────────────── */

    /** Build the LLM context string from raw ctx data. */
    protected abstract String buildContext(FlowContext ctx, String code, String name, Market market);

    /** Execute the LLM call and return the parsed JSON response. */
    protected abstract JsonObject callLlm(String context, String name, Market market) throws Exception;

    /** Prompt template for this analyst. */
    protected abstract String prompt(Market m);

    /** 流派导语 — 分析师按"本流派对自己维度的权重与触发变量"组织结论，
     *  不再向中立视角输出（同一下游权重体系，证据侧与决策侧对齐）。 */
    /** 缓存键的风格维度 — 与 stylePreface 的导语同源（无档案时归 default）。 */
    static String ctxStyleId(FlowContext ctx) {
        String id = ctx.<String>getAs(KEY.INVEST_STYLE_ID);
        return id != null ? id : "";
    }

    public static String stylePreface(FlowContext ctx) {
        String s = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, "");
        return s.isBlank() ? "" : "\n\n=== 当前投资流派（你的报告将按此权重与视角进入下游决策；"
            + "高权重维度给决定性证据，低权重简述即可） ===\n" + s + "\n";
    }

    /** LLM 调用用系统提示 = 子类 prompt + 共用输出纪律（JSON 单对象/禁 ASCII 引号）。 */
    protected final String systemPrompt(Market m) {
        return prompt(m) + PromptRules.JSON_OUT + PromptRules.limits("llm_summary <=200 chars");
    }

    /** Fallback message when LLM call fails. */
    protected abstract String failMessage();

    /** Whether this analyst supports a given market (default true). */
    protected boolean supportsMarket(Market m) { return true; }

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
    static LocalDataStore requireStore(DataSession session, LocalDataStore store) {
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
    protected static String anchor(com.jujin.agent.data.StockIdentity identity,
                                   com.jujin.agent.data.StockInfo info) {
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
