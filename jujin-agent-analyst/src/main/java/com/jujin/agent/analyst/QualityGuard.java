package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.QualityGateInput;
import com.jujin.agent.analyst.contract.QualityGateOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code core:quality_gate} DAG 节点 — 数据质量门控。
 *
 * <p>检查 7 位分析师的数据质量，统计失败数，产出质量摘要。
 * 注册方式（{@code AnalyseGraph.registerMarkers()}）：
 * <pre>{code}
 * idx.register(qualityGuard::accept, Set.of("core:quality_gate"));
 * </pre>
 */
public final class QualityGuard {

    private static final Logger LOG = LoggerFactory.getLogger(QualityGuard.class);

    private final QualityGateService qualityGateService;

    @Inject
    public QualityGuard(QualityGateService qualityGateService) {
        this.qualityGateService = qualityGateService;
    }

    /** 执行数据质量门控。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new QualityGateInput(ctx);
        long t0 = System.currentTimeMillis();
        try {
            LOG.info("Quality gate running for {}@{}", input.code(), input.market());
            var snapshot = qualityGateService.assess(ctx, AnalystRegistry.ALL, input.code());
            QualityGateOutput.commit(ctx, snapshot.summary(), snapshot.failCount(),
                7, snapshot.totalChars());
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Quality gate done for {}: {}/7 passing, {} chars ({} ms)",
                input.code(), 7 - snapshot.failCount(), snapshot.totalChars(), elapsed);
        } catch (Exception e) {
            LOG.error("Quality gate failed: {}", e.getMessage(), e);
            QualityGateOutput.commitError(ctx, e.getMessage());
        }
    }
}
