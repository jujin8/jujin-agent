package com.jujin.agent.runtime.prompt;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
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
    void addSkipsBlankAndUsesInsertionOrder() {
        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "first", "a");
        PromptSections.add(sections, "blank", " ");
        PromptSections.addHeading(sections, "Head", "body");
        assertEquals(2, sections.size());
        assertEquals(0, sections.get(0).order());
        assertEquals(1, sections.get(1).order());
        assertEquals("a\n\n=== Head ===\nbody", PromptSections.assemble("", sections));
    }

    @Test
    void emptySectionsKeepPrefixUnchanged() {
        assertEquals("STABLE", PromptSections.assemble("STABLE", List.of()));
        assertEquals("STABLE", PromptSections.assemble("STABLE", null));
    }
}
