package com.jujin.agent.abilities.support;

import com.jujin.agent.abilities.support.ToolArgs;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 工具参数解析的共享口径：代码、日期、整数、布尔与 schema。 */
class ToolArgsTest {

    @Test
    void normalizesAShareCodesOnly() {
        assertEquals("600519", ToolArgs.normalizeCode(" sh600519 "));
        assertEquals("600519", ToolArgs.normalizeCode("600519.SH"));
        assertEquals("000001", ToolArgs.normalizeCode("SZ000001"));
        assertNull(ToolArgs.normalizeCode("AAPL"));
        assertNull(ToolArgs.normalizeCode(null));
    }

    @Test
    void parsesDatesAndRejectsBadFormat() {
        assertEquals(LocalDate.of(2026, 11, 30), ToolArgs.parseDate("2026-11-30"));
        assertNull(ToolArgs.parseDate(null));
        assertNull(ToolArgs.parseDate("  "));
        var e = assertThrows(IllegalArgumentException.class, () -> ToolArgs.parseDate("2026/11/30"));
        assertTrue(e.getMessage().contains("YYYY-MM-DD"), e.getMessage());
    }

    @Test
    void integerAndBooleanParsing() {
        var args = Map.<String, Object>of("n", "12", "bad", "x", "b", "yes");
        assertEquals(12, ToolArgs.intArg(args, "n", 0));
        assertEquals(3, ToolArgs.intArg(args, "missing", 3));
        assertEquals(3, ToolArgs.intArg(args, "bad", 3));
        assertEquals(Integer.valueOf(12), ToolArgs.intOrNull("12"));
        assertNull(ToolArgs.intOrNull("x"));
        assertNull(ToolArgs.intOrNull(null));
        assertTrue(ToolArgs.boolArg(args, "b", false));
        assertTrue(ToolArgs.boolArg(Map.<String, Object>of("b", "1"), "b", false));
        assertFalse(ToolArgs.boolArg(Map.<String, Object>of("b", "n"), "b", true));
    }

    @Test
    void schemaIsAlwaysObject() {
        var schema = ToolArgs.schema(Map.of("code", Map.of("type", "string")), List.of("code"));
        assertEquals("object", schema.get("type"));
        assertEquals(List.of("code"), schema.get("required"));
    }
}
