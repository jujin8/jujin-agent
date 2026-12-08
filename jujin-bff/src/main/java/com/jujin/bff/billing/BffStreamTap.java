package com.jujin.bff.billing;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从 SSE 字节流中找 turn_end 的 sessionId/turnId；只保留有限尾部，避免流式响应占满内存。 */
public final class BffStreamTap {

    public record TurnRef(String sessionId, String turnId) {}

    private static final Pattern TURN_ID = Pattern.compile("\"turnId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SESSION_ID = Pattern.compile("\"sessionId\"\\s*:\\s*\"([^\"]+)\"");
    private static final int MAX_BUFFER = 256 * 1024;

    private final StringBuilder tail = new StringBuilder();
    private TurnRef turnEnd;

    public void accept(String chunk) {
        if (chunk == null || chunk.isEmpty() || turnEnd != null) return;
        tail.append(chunk);
        if (tail.length() > MAX_BUFFER) tail.delete(0, tail.length() - MAX_BUFFER);
        if (tail.indexOf("\"turn_end\"") < 0) return;
        Matcher turn = TURN_ID.matcher(tail);
        Matcher session = SESSION_ID.matcher(tail);
        if (turn.find() && session.find()) {
            turnEnd = new TurnRef(session.group(1), turn.group(1));
        }
    }

    public TurnRef turnEnd() { return turnEnd; }
}
