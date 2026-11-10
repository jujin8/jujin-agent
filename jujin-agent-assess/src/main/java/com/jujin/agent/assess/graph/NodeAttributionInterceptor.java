package com.jujin.agent.assess.graph;

import com.jujin.agent.assess.core.NodeLabels;

import com.jujin.agent.assess.node.DiagnosisInterceptor;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.contract.PipelineContract;

import com.jujin.agent.storage.port.AttributionPort;
import com.jujin.agent.storage.port.NodeRun;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 节点归因拦截器 —— 记录**每个 DAG 节点**的耗时与成败。
 *
 * <p><b>为什么单独一个拦截器，而不是塞进 {@link DiagnosisInterceptor}</b>：后者在
 * {@code listener == null} 时直接早退（它服务的是 SSE 推送）。而**归因与有没有人订阅
 * 无关** —— 批量诊断、回测回放、定时任务都不带 listener，若把埋点挂在同一个早退之后，
 * 恰恰是这些最需要成本分析的长任务没有数据。
 *
 * <p><b>记录什么</b>：{@code (as_of, market, ticker, style, node)} → 耗时 / 成败 / 错误。
 * 同键覆盖，所以重跑幂等；{@code slowestNodes()} 按耗时降序直接回答"哪一步慢"。
 *
 * <p><b>绝不影响诊断</b>：任何异常都被 {@link AttributionPort} 内部吞掉（debug 级），
 * 本类只负责计时与取上下文。
 */
public final class NodeAttributionInterceptor implements FlowInterceptor {

    private final AttributionPort store;
    /** 节点开始时间：key = 节点 id（同一 ctx 内串行执行，够用）。 */
    private final Map<String, Long> started = new ConcurrentHashMap<>();

    @Inject
    public NodeAttributionInterceptor(AttributionPort store) {
        this.store = store;
    }

    /**
     * 账户身份来自 {@code FlowContext}，**不回落到默认值**。
     *
     * <p>回落的后果是"诊断数据写进 local 账户" —— 多账户时这是数据污染，
     * 且不会报错。宁可记成 {@code _unknown} 让它在统计里显形。
     */
    private static String accountOf(FlowContext ctx) {
        String a = ctx.getAs(KEY.ACCOUNT_ID);
        return a == null || a.isBlank() ? "_unknown" : a;
    }

    @Override
    public void onNodeStart(FlowContext ctx, Node node) {
        if (PipelineContract.isStructural(node)) return;
        started.put(node.id(), System.currentTimeMillis());
    }

    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        if (PipelineContract.isStructural(node)) return;

        Long t0 = started.remove(node.id());
        long elapsed = t0 == null ? -1 : System.currentTimeMillis() - t0;
        if (elapsed < 0) return;   // 没见到开始（异常路径）→ 不记半条数据

        store.recordNode(accountOf(ctx), buildRun(
            node.id(),
            NodeLabels.resolveLabel(node),
            asOf(ctx),
            str(ctx.getOrDefault(KEY.MARKET, null)),
            str(ctx.getOrDefault(KEY.CODE, null)),
            str(ctx.getOrDefault(KEY.INVEST_STYLE_ID, null)),
            elapsed,
            ctx.getAs(KEY.error(node.id()))));
    }

    /**
     * 组装一条归因记录 —— **纯函数**，可单测。
     *
     * <p>抽出来是因为这层映射有好几处容易错且不报错：错误为 null 要映射成 {@code ok=true}；
     * 空 ticker/style 要归一成空串（表里是 NOT NULL DEFAULT ''，直接传 null 会写失败）；
     * 日期可能来自字符串。这些都是"静默错"，值得有测试盯着。
     */
    public static NodeRun buildRun(String nodeId, String label, LocalDate asOf,
                                             String market, String ticker, String style,
                                             long elapsedMs, String error) {
        return new NodeRun(
            asOf == null ? LocalDate.now() : asOf,
            market == null || market.isBlank() ? "CN" : market,
            ticker == null ? "" : ticker,
            style == null ? "" : style,
            nodeId,
            label,
            Math.max(elapsedMs, 0),
            error == null,
            error);
    }

    /** 日期归一：{@link LocalDate}、ISO 文本、空值都能吃。包内可见以便单测。 */
    public static LocalDate normalizeDate(Object raw) {
        if (raw instanceof LocalDate ld) return ld;
        if (raw instanceof java.sql.Date d) return d.toLocalDate();
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
            } catch (RuntimeException ignored) { }
        }
        return LocalDate.now();
    }

    // ── helpers ─────────────────────────────────────────────

    /** 诊断日期：优先回测日期（回放场景），否则用当天。 */
    private static LocalDate asOf(FlowContext ctx) {
    return normalizeDate(ctx.getOrDefault(KEY.BACKTEST_DATE, null));
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
