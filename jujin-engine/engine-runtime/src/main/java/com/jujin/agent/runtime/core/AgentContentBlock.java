package com.jujin.agent.runtime.core;

import java.util.List;

/** 模型回复中的可展示内容块；工具调用单独放在 {@link AgentReply#toolCalls()}。 */
public sealed interface AgentContentBlock
        permits AgentContentBlock.Text, AgentContentBlock.Thinking {

    /** 普通正文；引用属于该文本块，位置在块尾。 */
    record Text(String text, List<AgentCitation> citations) implements AgentContentBlock {
        public Text {
            if (text == null) text = "";
            if (citations == null) citations = List.of();
        }

        public Text(String text) {
            this(text, List.of());
        }
    }

    /** 思考内容；signature 由 provider 提供，OpenAI 兼容路径通常为空。 */
    record Thinking(String thinking, String signature) implements AgentContentBlock {
        public Thinking {
            if (thinking == null) thinking = "";
            if (signature == null) signature = "";
        }

        public Thinking(String thinking) {
            this(thinking, "");
        }
    }
}
