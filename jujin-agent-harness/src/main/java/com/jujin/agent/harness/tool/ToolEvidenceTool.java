package com.jujin.agent.harness.tool;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;

import java.util.List;
import java.util.Map;

/**
 * 按 evidenceId 展开历史工具调用的原始结果。
 *
 * <p>台账只把摘要带进下一轮；完整正文留在会话事件流里。这个工具是“需要时再展开”
 * 的唯一入口，避免模型把旧财报/回测正文反复塞回上下文。
 */
public final class ToolEvidenceTool implements Tool {

    public static final String NAME = "get_tool_evidence";

    private final ToolLedger ledger;

    public ToolEvidenceTool(ToolLedger ledger) {
        this.ledger = ledger == null ? ToolLedger.empty() : ledger;
    }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "展开一条历史工具调用的原始结果（按台账中的 evidenceId）。";
    }

    @Override public String whenToUse() {
        return "需要核对上一轮工具的原文、具体字段或完整输出时；摘要足够时不要展开";
    }

    @Override public Sensitivity sensitivity() {
        return Sensitivity.READ;
    }

    @Override public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "evidenceId", Map.of("type", "string",
                    "description", "历史工具台账里的 evidenceId（不是股票代码）")),
            "required", List.of("evidenceId"));
    }

    @Override public ToolResult invoke(Map<String, Object> args) {
        String evidenceId = args == null ? "" : String.valueOf(args.get("evidenceId")).strip();
        if (evidenceId.isBlank() || "null".equals(evidenceId)) {
            return ToolResult.failed("缺少 evidenceId：请从历史工具台账复制。");
        }
        if (ledger.find(evidenceId).isEmpty()) {
            return ToolResult.failed("没有找到 evidenceId=" + evidenceId
                + "；请只使用台账中出现的 evidenceId。");
        }
        return ToolResult.ok(ledger.expand(evidenceId));
    }
}
