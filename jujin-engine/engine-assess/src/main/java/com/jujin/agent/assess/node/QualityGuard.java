package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.AnalystRoster;
import com.jujin.agent.assess.core.RoleCatalog;

import com.jujin.agent.assess.contract.QualityGateInput;
import com.jujin.agent.assess.contract.QualityGateOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import com.jujin.agent.storage.port.Snapshot;

/**
 * {@code core:quality_gate} DAG 节点 — 数据质量门控。
 *
 * <p>检查 7 位分析师报告，按长度和失败标记评级 A-F，产出质量摘要。
 */
public final class QualityGuard {

    private static final Logger LOG = LoggerFactory.getLogger(QualityGuard.class);

    private static final int MIN_REPORT_LENGTH = 200;
    private static final List<String> FAILURE_MARKERS = List.of(
        "无法获取", "I cannot retrieve", "I don't have access",
        "unable to fetch", "工具调用失败", "无分析", "分析失败", "暂不可用");

    /** 评估结果快照。 */
    public record Snapshot(String summary, int failCount, int totalChars) {}

    /** 执行数据质量门控。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new QualityGateInput(ctx);
        long t0 = System.currentTimeMillis();
        try {
            LOG.info("Quality gate running for {}@{}", input.code(), input.market());
            var snapshot = assess(ctx, RoleCatalog.STANDARD.analystRoster(), input.code());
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

    /** 评估所有分析师报告，按硬检查评级 A-F，返回快照。 */
    public Snapshot assess(FlowContext ctx, AnalystRoster roster, String code) {
        var hardSummary = new StringBuilder();
        int failCount = 0, totalChars = 0;

        for (var a : roster.analysts()) {
            String report = NodeOutput.output(ctx, a.id());
            String reportText = report != null ? report : "";
            int len = reportText.length();
            totalChars += len;

            boolean tooShort = len < MIN_REPORT_LENGTH;
            int markers = 0;
            for (String m : FAILURE_MARKERS) {
                if (reportText.contains(m)) markers++;
            }
            boolean hasFailures = markers > 0 && (len - markers * 20) < MIN_REPORT_LENGTH;

            String grade;
            if (len == 0) { grade = "F"; failCount++; }
            else if (hasFailures) { grade = "D"; failCount++; }
            else if (tooShort) { grade = "C"; failCount++; }
            else if (markers > 0) { grade = "B"; }
            else { grade = "A"; }

            hardSummary.append("- ").append(a.label()).append(": [").append(grade).append("] ")
                .append(len).append(" chars");
            if (markers > 0) hardSummary.append(" (").append(markers).append(" failure markers)");
            hardSummary.append("\n");
        }

        String summary = "## 数据质量门控\n\n"
            + "**标的**: " + code + "\n\n"
            + "### 硬检查\n" + hardSummary + "\n"
            + (failCount >= 4 ? "(跳过LLM复审 — " + failCount + "/7 报告未通过硬检查)\n" : "");
        return new Snapshot(summary, failCount, totalChars);
    }
}
