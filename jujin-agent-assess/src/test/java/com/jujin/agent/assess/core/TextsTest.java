package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TextsTest {

    @Test
    void firstFlattensAndTruncates() {
        assertEquals("", Texts.first(null, 10));
        assertEquals("a b", Texts.first("a\nb", 10));
        assertEquals("abc…", Texts.first("abcdef", 3));
    }
}
