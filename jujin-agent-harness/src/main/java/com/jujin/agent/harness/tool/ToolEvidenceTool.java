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
        return "按台账 evidenceId 分段展开历史工具调用的原始结果（单次截断，带 nextOffset）。";
    }

    @Override public String whenToUse() {
        return "台账摘要不足以回答（缺关键字段/原文/数值口径）时；摘要足够时不要展开";
    }

    @Override public Sensitivity sensitivity() {
        return Sensitivity.READ;
    }

    @Override public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "evidenceId", Map.of("type", "string",
                    "description", "历史工具台账里的 evidenceId（不是股票代码）"),
                "offset", Map.of("type", "integer",
                    "description", "从第几个字符开始取，默认 0；用返回的 nextOffset 继续"),
                "maxChars", Map.of("type", "integer",
                    "description", "本次最多取多少字符，默认 4000，上限 8000")),
            "required", List.of("evidenceId"));
    }

    @Override public ToolResult invoke(Map<String, Object> args) {
        if (ledger.isEmpty()) {
            return ToolResult.ok("当前会话还没有历史工具证据；先调用其他工具形成台账后再使用本工具。");
        }
        String evidenceId = args == null ? "" : String.valueOf(args.get("evidenceId")).strip();
        if (evidenceId.isBlank() || "null".equals(evidenceId)) {
            return ToolResult.failed("缺少 evidenceId：请从历史工具台账复制。");
        }
        if (ledger.find(evidenceId).isEmpty()) {
            return ToolResult.failed("没有找到 evidenceId=" + evidenceId
                + "；请只使用台账中出现的 evidenceId。");
        }
        Integer offset = intArg(args, "offset");
        Integer maxChars = intArg(args, "maxChars");
        if (offset == null || maxChars == null) {
            return ToolResult.failed("offset/maxChars 必须是整数；offset 默认 0，maxChars 默认 "
                + ToolLedger.DEFAULT_EVIDENCE_PAGE_CHARS + "。");
        }
        if (offset < 0) return ToolResult.failed("offset 不能为负数。");
        if (maxChars < 1) return ToolResult.failed("maxChars 必须大于 0。");
        return ToolResult.ok(ledger.expand(evidenceId, offset, maxChars));
    }

    /** 缺省值走台账默认；存在但非整数返回 null（显式报错，不静默忽略）。 */
    private static Integer intArg(Map<String, Object> args, String key) {
        Object raw = args == null ? null : args.get(key);
        if (raw == null || String.valueOf(raw).isBlank()) {
            return "offset".equals(key) ? 0 : ToolLedger.DEFAULT_EVIDENCE_PAGE_CHARS;
        }
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
