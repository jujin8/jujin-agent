package com.jujin.agent.runtime.prompt;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PromptSectionsTest {

    @Test
    void sortsTrimsAndDropsEmptySections() {
        var out = PromptSections.assemble("STABLE", List.of(
            new PromptSection("late", 20, "  late  "),
            new PromptSection("empty", 10, " "),
            new PromptSection("early", 0, " early ")));
        assertEquals("STABLE\n\nearly\n\nlate", out);
    }

    @Test
    void emptySectionsKeepPrefixUnchanged() {
        assertEquals("STABLE", PromptSections.assemble("STABLE", List.of()));
        assertEquals("STABLE", PromptSections.assemble("STABLE", null));
    }
}
