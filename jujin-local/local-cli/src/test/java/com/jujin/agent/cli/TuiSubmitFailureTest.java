package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 提交失败文案：409 是待审批，不是网络错误；必须能指向 /approvals。 */
class TuiSubmitFailureTest {

    @Test
    void approvalPendingShowsReasonAndApprovalGuidance() {
        String text = TuiTurnStream.submitFailureText(409,
            "{\"accepted\":false,\"reason\":\"工具审批待处理\",\"sessionId\":\"main\"}",
            "http://127.0.0.1:8080");

        assertTrue(text.contains("有工具审批待处理"), text);
        assertTrue(text.contains("工具审批待处理"), text);
        assertTrue(text.contains("/approvals"), text);
        assertTrue(text.contains("本条消息未提交"), text);
        assertFalse(text.contains("HTTP 409"), "不应只显示裸 HTTP 状态: " + text);
    }

    @Test
    void llmNotConfiguredKeepsSetupHint() {
        String text = TuiTurnStream.submitFailureText(503,
            "{\"error\":\"LLM not configured\",\"help\":\"打开 /setup 完成模型设置\"}",
            "http://127.0.0.1:8080");

        assertTrue(text.contains("模型未配置"), text);
        assertTrue(text.contains("打开 /setup"), text);
        assertTrue(text.contains("http://127.0.0.1:8080/setup"), text);
    }

    @Test
    void unauthorizedPointsToSetup() {
        String text = TuiTurnStream.submitFailureText(401, "{}", "http://127.0.0.1:8080");
        assertTrue(text.contains("认证失败"), text);
        assertTrue(text.contains("/setup"), text);
    }

    @Test
    void otherFailuresKeepHttpStatusAndError() {
        String text = TuiTurnStream.submitFailureText(500,
            "{\"error\":\"boom\"}", "http://127.0.0.1:8080");
        assertTrue(text.contains("HTTP 500"), text);
        assertTrue(text.contains("boom"), text);
    }
}
