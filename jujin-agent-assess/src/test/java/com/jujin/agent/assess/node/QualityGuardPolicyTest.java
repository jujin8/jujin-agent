package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 政策维度失败必须被质量门计为失败，而不是安静地当一条中性报告。 */
class QualityGuardPolicyTest {

    @Test
    void missingPolicyDimensionCountsAsFailure() {
        var ctx = FlowContext.of();
        for (var a : RoleCatalog.STANDARD.analysts()) {
            NodeOutput.put(ctx, a.id(), "有效分析".repeat(60), "neutral");
        }
        // AnalystBase 在拒答/重试耗尽后写的降级文本
        NodeOutput.put(ctx, "analyst_policy", "政策分析暂不可用", "neutral");

        var snapshot = new QualityGuard().assess(ctx, RoleCatalog.STANDARD.analystRoster(), "600519");

        assertEquals(1, snapshot.failCount(), "政策维度缺失必须计入失败数");
        assertTrue(snapshot.summary().contains("政策"), snapshot.summary());
        assertTrue(snapshot.summary().contains("[D]") || snapshot.summary().contains("[F]"),
            "失败维度不能显示成 A/B/C：" + snapshot.summary());
    }
}
