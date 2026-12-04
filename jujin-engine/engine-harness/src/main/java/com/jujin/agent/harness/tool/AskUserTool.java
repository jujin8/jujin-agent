package com.jujin.agent.harness.tool;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 记录一个**独立于本轮**的用户问题。
 *
 * <p>它不进入审批、不把会话卡成 {@code AWAITING_USER}，也不阻塞工具循环；调用后
 * 模型可以继续做能做的部分并结束。用户之后通过会话问题 API 回答，回答会落成
 * {@code question_answered} 事件和一条普通 user 消息，供下一轮使用。
 */
public final class AskUserTool implements Tool {

    public static final String NAME = "ask_user";
    public static final int MAX_QUESTION_CHARS = 2_000;
    private static final int MAX_OPTIONS = 6;
    private static final int MAX_OPTION_CHARS = 120;

    private final AbilityContext.EventSink events;
    private final String sessionId;

    public AskUserTool(AbilityContext.EventSink events, String sessionId) {
        this.events = events == null ? AbilityContext.EventSink.NOOP : events;
        this.sessionId = sessionId == null ? "" : sessionId;
    }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "记录一个需要用户补充/选择的问题；问题独立于本轮，不会阻塞执行。"
            + "调用后不要重复询问，也不要在同一轮等待答复。";
    }

    @Override public String whenToUse() {
        return "缺少用户偏好、口径或是否继续深挖的产品决策时；审批授权不适用（用审批工具）";
    }

    @Override public Sensitivity sensitivity() {
        return Sensitivity.READ;   // 只记录问题，不产生外部写操作
    }

    @Override public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "question", Map.of("type", "string",
                    "description", "要问用户的完整问题，最多 " + MAX_QUESTION_CHARS + " 字符"),
                "options", Map.of("type", "array",
                    "description", "可选的单选选项，最多 " + MAX_OPTIONS + " 个",
                    "items", Map.of("type", "string"))),
            "required", List.of("question"));
    }

    @Override public ToolResult invoke(Map<String, Object> args) {
        String question = args == null ? "" : String.valueOf(args.get("question")).strip();
        if (question.isBlank() || "null".equals(question)) {
            return ToolResult.failed("缺少 question：请写出要问用户的完整问题。");
        }
        if (question.length() > MAX_QUESTION_CHARS) {
            return ToolResult.failed("question 超过 " + MAX_QUESTION_CHARS + " 字符，请缩短。");
        }
        List<String> options;
        try {
            options = options(args == null ? null : args.get("options"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }

        String questionId = "q_" + UUID.randomUUID().toString().replace("-", "");
        var data = new LinkedHashMap<String, Object>();
        data.put("questionId", questionId);
        data.put("text", question);
        data.put("options", options);
        if (!sessionId.isBlank()) data.put("sessionId", sessionId);
        try {
            events.accept(SessionEventType.QUESTION_REQUESTED.type(), data);
        } catch (RuntimeException e) {
            return ToolResult.failed("问题登记失败：" + e.getMessage());
        }
        return ToolResult.ok("问题已登记（questionId=" + questionId
            + "）。不要等待答复，也不要在本轮重复询问；用户会在之后回答。");
    }

    private static List<String> options(Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("options 必须是字符串数组。");
        }
        var out = new ArrayList<String>();
        for (Object o : list) {
            if (out.size() >= MAX_OPTIONS) {
                throw new IllegalArgumentException("options 最多 " + MAX_OPTIONS + " 个。");
            }
            String s = o == null ? "" : String.valueOf(o).strip();
            if (s.isBlank()) continue;
            if (s.length() > MAX_OPTION_CHARS) {
                throw new IllegalArgumentException("单个 option 超过 " + MAX_OPTION_CHARS + " 字符。");
            }
            out.add(s);
        }
        return List.copyOf(out);
    }
}
