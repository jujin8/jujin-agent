package com.jujin.agent.assess.render;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用户消息正文也走 Markdown 模板：形状稳定，数据里的花括号不能被误判成占位符。 */
class PromptMessagesTest {

    @Test
    void briefingKeepsFactsAndRosterInTheUserBody() {
        String p = AgentPrompts.briefing("600519", "贵州茅台", Market.CN, "2026-11-16",
            "value", "收盘 100", List.of("market — 技术面"));
        assertTrue(p.startsWith("标的：贵州茅台（600519）"), p);
        assertTrue(p.contains("已知事实（未经分析）：\n收盘 100"));
        assertTrue(p.contains("- market — 技术面"));
        assertTrue(p.contains("先决定需要哪些维度"));
    }

    @Test
    void reflectionPromptKeepsDataBracesLiteral() throws Exception {
        String[] captured = new String[1];
        LlmClient fake = new LlmClient() {
            @Override
            public JsonObject chatStructured(String systemPrompt, String userMessage) {
                captured[0] = userMessage;
                return null;
            }

            @Override
            public JsonObject chatTurn(List<Map<String, Object>> messages, List<LlmClient.Tool> tools) {
                throw new UnsupportedOperationException();
            }
        };
        DiagnosisPrompts.generateReflection(fake, "600519", "BUY", 70,
            0.1, 0.02, 10, "reason {{literal}}", "{}", null, "value");
        assertTrue(captured[0].startsWith("Invest style at time of decision: value"));
        assertTrue(captured[0].contains("Stock: 600519 | Decision: BUY | Original confidence: 70%"));
        assertTrue(captured[0].contains("Outcome after 10 days: raw +10.0% | alpha +2.0%"));
        assertTrue(captured[0].contains("reason {{literal}}"));
        assertFalse(captured[0].contains("prompts/diagnosis-reflection"));
    }
}
