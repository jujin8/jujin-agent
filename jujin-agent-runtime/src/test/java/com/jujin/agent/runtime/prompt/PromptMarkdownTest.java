package com.jujin.agent.runtime.prompt;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PromptMarkdownTest {

    @Test
    void loadsAndReplacesPlaceholders() {
        assertEquals("Hello world.", PromptMarkdown.load(
            PromptMarkdownTest.class, "prompts/prompt-test.md", Map.of("name", "world")));
    }

    @Test
    void unresolvedPlaceholderFails() {
        assertThrows(IllegalStateException.class,
            () -> PromptMarkdown.load(PromptMarkdownTest.class, "prompts/prompt-test.md", Map.of()));
    }

    @Test
    void replacementMayContainBraces() {
        assertEquals("Hello {{raw}}.", PromptMarkdown.load(
            PromptMarkdownTest.class, "prompts/prompt-test.md", Map.of("name", "{{raw}}")));
    }
}
