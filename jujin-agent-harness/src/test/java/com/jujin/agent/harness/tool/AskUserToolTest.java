package com.jujin.agent.harness.tool;

import com.jujin.agent.runtime.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 问题工具的边界：只登记问题，不阻塞；非法参数要让模型看见。 */
class AskUserToolTest {

    @Test
    void invokeRecordsQuestionAndOptions() {
        var seen = new ArrayList<Map<String, Object>>();
        var tool = new AskUserTool((type, data) -> seen.add(Map.of("type", type, "data", data)), "s1");

        ToolResult r = tool.invoke(Map.of("question", "按哪种口径？",
            "options", List.of("估值", "催化")));

        assertTrue(r.executed(), r.text());
        assertEquals(1, seen.size());
        assertEquals("question_requested", seen.get(0).get("type"));
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) seen.get(0).get("data");
        assertEquals("按哪种口径？", data.get("text"));
        assertEquals(List.of("估值", "催化"), data.get("options"));
        assertTrue(String.valueOf(data.get("questionId")).startsWith("q_"));
    }

    @Test
    void invalidArgumentsFailWithoutRecording() {
        var seen = new ArrayList<String>();
        var tool = new AskUserTool((type, data) -> seen.add(type), "s1");

        assertFalse(tool.invoke(Map.of("question", "  ")).executed());
        assertFalse(tool.invoke(Map.of("question", "x".repeat(AskUserTool.MAX_QUESTION_CHARS + 1)))
            .executed());
        assertFalse(tool.invoke(Map.of("question", "q", "options", List.of("1", "2", "3", "4", "5", "6", "7")))
            .executed());
        assertTrue(seen.isEmpty(), "非法参数不能留下半条问题");
    }

    @Test
    void sinkFailureIsReportedToModel() {
        var tool = new AskUserTool((type, data) -> {
            throw new IllegalStateException("session closed");
        }, "s1");

        var r = tool.invoke(Map.of("question", "q"));
        assertFalse(r.executed());
        assertTrue(r.text().contains("session closed"), r.text());
    }
}
