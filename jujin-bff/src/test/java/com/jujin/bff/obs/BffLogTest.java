package com.jujin.bff.obs;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class BffLogTest {

    @Test
    void escapesControlCharsAndQuotesInFields() {
        var captured = new ByteArrayOutputStream();
        var oldErr = System.err;
        try {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            BffLog.warn("upstream_error", "requestId", "req-1", "error",
                "line1\nline2 \"quoted\" = x");
        } finally {
            System.setErr(oldErr);
        }
        String line = captured.toString(StandardCharsets.UTF_8).strip();
        assertTrue(line.contains(" WARN [bff] event=upstream_error requestId=req-1 error="), line);
        assertTrue(line.contains("\\nline2"), "换行必须转义，不能伪造第二条日志: " + line);
        assertTrue(line.contains("\\\"quoted\\\""), line);
        assertEquals(1, captured.toString(StandardCharsets.UTF_8).lines().count());
    }

    @Test
    void includesTimestampAndStackForError() {
        var captured = new ByteArrayOutputStream();
        var oldErr = System.err;
        try {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            BffLog.error("request_unhandled_error",
                new IllegalStateException("boom"), "requestId", "req-2");
        } finally {
            System.setErr(oldErr);
        }
        String text = captured.toString(StandardCharsets.UTF_8);
        assertTrue(text.startsWith("20"), "第一行需以 ISO 时间戳开头: " + text);
        assertTrue(text.contains("ERROR [bff] event=request_unhandled_error requestId=req-2"), text);
        assertTrue(text.contains("IllegalStateException: boom"), text);
    }
}
