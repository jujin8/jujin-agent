package com.jujin.agent.runtime.evidence;

import com.jujin.agent.storage.evidence.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 取证据的统一入口 —— **前视防护与"未配置"判定只在这里做一次**。
 *
 * <p>为什么要有这一层，而不是让每个 source 自己判：
 * <ul>
 *   <li><b>asOf</b>：回测/历史模式不许看到"未来"。让 7 个 source 各自记得过滤，
 *       迟早漏一个，而漏的那次不会报错 —— 它会悄悄给出一个更好的回测成绩。</li>
 *   <li><b>未配置</b>：source 没接时要回 {@link EvidenceStatus#NOT_CONFIGURED}，
 *       不能变成空结果。统一在这里兜住，调用方只需处理一种形状。</li>
 * </ul>
 *
 * <p>网关**不做**的事情：不做跨 source 的自动重试或换源（那会把"这条源坏了"盖过去）；
 * 不排序、不融合 —— 那是检索器（Retriever）的事，不是网关的事。
 */
public final class EvidenceGateway {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(EvidenceGateway.class);

    private final List<EvidenceSource> sources;

    @com.jujin.freeway.ioc.annotation.Inject
    public EvidenceGateway(List<EvidenceSource> sources) {
        this.sources = sources == null ? List.of() : List.copyOf(sources);
        // 启动时把"有哪些证据源"打出来：漏 contribute 时不会报错，只会少一条路（与能力池同款坑）
        LOG.info("[evidence] sources={}", this.sources.stream().map(EvidenceSource::id).toList());
    }

    public List<EvidenceSource> sources() {
        return sources;
    }

    public Optional<EvidenceSource> source(String id) {
        return sources.stream().filter(s -> s.id().equals(id)).findFirst();
    }

    /**
     * 带账本的取用：返回的证据带上 run 级编号（`E1`、`E2`…）。
     *
     * <p>编号在**网关**分配，不在工具里分配 —— 工具会各自数数，跨工具就重号了。
     */
    public EvidenceResult retrieve(String sourceId, EvidenceQuery query, EvidenceScope scope,
                                   EvidenceLedger ledger) {
        var r = retrieve(sourceId, query, scope);
        if (ledger == null || r.items().isEmpty()) return r;
        var numbered = r.items().stream().map(ledger::assign).toList();
        return new EvidenceResult(numbered, r.status(), r.note());
    }

    /** 按 id 取一次证据（不带编号；节点/内部调用用这个）。 */
    public EvidenceResult retrieve(String sourceId, EvidenceQuery query, EvidenceScope scope) {
        var src = source(sourceId).orElse(null);
        if (src == null) {
            return EvidenceResult.notConfigured("没有这个证据源：" + sourceId
                + "（可用：" + String.join(", ", sources.stream().map(EvidenceSource::id).toList()) + "）");
        }
        var ready = src.readiness(scope);
        if (ready != null && !ready.ready()) {
            return EvidenceResult.notConfigured(ready.note() == null ? "证据源未就绪：" + sourceId : ready.note());
        }
        try {
            return dropFuture(src.retrieve(query, scope), scope == null ? null : scope.asOf());
        } catch (RuntimeException e) {
            // source 自己没兜住也不能炸调用方：分类成 BAD_RESPONSE，并把原因说出来
            return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE,
                sourceId + " 取证据时异常：" + e.getMessage());
        }
    }

    /**
     * 前视防护：丢弃 {@code dated > asOf} 的证据。
     *
     * <p>保留原始 status（OK/EMPTY），只改 items 与 note；全被丢掉时降级成 EMPTY
     * 并说明原因 —— 让上游知道"不是没有，是都被过滤了"。
     */
    static EvidenceResult dropFuture(EvidenceResult r, LocalDate asOf) {
        if (r == null) return EvidenceResult.failed(EvidenceStatus.BAD_RESPONSE, "证据源没有返回结果");
        if (asOf == null || r.items().isEmpty()) return r;
        var kept = r.items().stream().filter(e -> !e.after(asOf)).toList();
        if (kept.size() == r.items().size()) return r;
        int dropped = r.items().size() - kept.size();
        String note = "已丢弃 " + dropped + " 条晚于 " + asOf + " 的证据（前视防护）"
            + (r.note() == null || r.note().isBlank() ? "" : "；" + r.note());
        return new EvidenceResult(kept,
            kept.isEmpty() ? EvidenceStatus.EMPTY : r.status(), note);
    }
}
